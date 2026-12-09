package me.spica27.spicamusic.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * 插件的 `Platform.xml.*` 能力。
 *
 * 主要用于处理 TTML 歌词：读取 `<tt>` 上的语言声明、按标签与属性查找节点、
 * 以及把翻译写回指定 `<p>` 节点。DOM 解析对命名空间前缀是原样保留的，
 * 因此 AMLL 那套 `itunes:` / `ttm:` 前缀不会被改写。
 */
internal object HostXml {
    fun handle(
        method: String,
        args: JsonArray,
    ): String =
        when (method) {
            "getRootAttributes" -> getRootAttributes(args.str(0))
            "findElements" -> findElements(args.str(0), args.element(1))
            "removeElements" -> removeElements(args.str(0), args.element(1))
            "replaceChildrenByAttr" -> replaceChildrenByAttr(args.str(0), args.element(1))
            else -> "null"
        }

    private fun getRootAttributes(xml: String): String {
        val document = parse(xml) ?: return "{}"
        val root = document.documentElement ?: return "{}"
        return buildJsonObject {
            attributesOf(root).forEach { (name, value) -> put(name, value) }
        }.toString()
    }

    private fun findElements(
        xml: String,
        query: JsonElement?,
    ): String {
        val document = parse(xml) ?: return "[]"
        val tag = query?.let { (it as? JsonObject)?.get("tag")?.jsonPrimitive?.content }
        val expectedAttributes =
            query
                ?.let { (it as? JsonObject)?.get("attrs") as? JsonObject }
                ?.mapValues { (_, value) -> value.jsonPrimitive.content }
                .orEmpty()

        val root = document.documentElement ?: return "[]"
        val matched =
            if (tag.isNullOrBlank()) {
                listOf(root)
            } else {
                val nodes = root.getElementsByTagName(tag)
                (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
            }

        return buildJsonArray {
            matched.forEach { element ->
                if (!matches(element, expectedAttributes)) return@forEach
                add(describe(element))
            }
        }.toString()
    }

    private fun removeElements(
        xml: String,
        query: JsonElement?,
    ): String {
        val document = parse(xml) ?: return xml
        val tag = query?.let { (it as? JsonObject)?.get("tag")?.jsonPrimitive?.content } ?: return xml
        val expectedAttributes =
            query
                ?.let { (it as? JsonObject)?.get("attrs") as? JsonObject }
                ?.mapValues { (_, value) -> value.jsonPrimitive.content }
                .orEmpty()

        val nodes = document.getElementsByTagName(tag)
        // 先收集再删除：NodeList 是实时的，边遍历边删会跳过元素
        val targets =
            (0 until nodes.length)
                .mapNotNull { nodes.item(it) as? Element }
                .filter { matches(it, expectedAttributes) }
        targets.forEach { element -> element.parentNode?.removeChild(element) }
        return if (targets.isEmpty()) xml else serialize(document)
    }

    private fun replaceChildrenByAttr(
        xml: String,
        options: JsonElement?,
    ): String {
        val document = parse(xml) ?: return xml
        val object0 = options as? JsonObject ?: return xml
        val targetTag = object0["targetTag"]?.jsonPrimitive?.content ?: return xml
        val keyAttr = object0["keyAttr"]?.jsonPrimitive?.content ?: return xml
        val replacements = object0["replacements"] as? JsonObject ?: return xml

        val nodes = document.getElementsByTagName(targetTag)
        var changed = false
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val key = element.getAttribute(keyAttr)?.takeIf { it.isNotBlank() } ?: continue
            val replacement = replacements[key] as? JsonObject ?: continue
            val mode = replacement["mode"]?.jsonPrimitive?.content.orEmpty()
            val value = replacement["value"]?.jsonPrimitive?.content.orEmpty()

            // 只做纯文本替换：解析片段会引入命名空间前缀问题，交给插件自己处理
            if (mode == "text") {
                while (element.firstChild != null) element.removeChild(element.firstChild)
                element.appendChild(document.createTextNode(value))
                changed = true
            }
        }
        return if (changed) serialize(document) else xml
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    private fun parse(xml: String) =
        runCatching {
            val factory =
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                    // 歌词文件来自网络，禁用外部实体
                    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                    runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                    runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                    isExpandEntityReferences = false
                }
            factory
                .newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        }.onFailure { Timber.tag(TAG).w(it, "XML 解析失败") }.getOrNull()

    private fun serialize(document: org.w3c.dom.Document): String =
        runCatching {
            val transformer = TransformerFactory.newInstance().newTransformer()
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
            val writer = StringWriter()
            transformer.transform(DOMSource(document), StreamResult(writer))
            writer.toString()
        }.getOrElse { "" }

    private fun describe(element: Element): JsonObject =
        buildJsonObject {
            put("tag", element.tagName)
            put(
                "attrs",
                buildJsonObject {
                    attributesOf(element).forEach { (name, value) -> put(name, value) }
                },
            )
            put("text", element.textContent.orEmpty())
            put("innerXml", innerXml(element))
            put(
                "children",
                buildJsonArray {
                    val children = element.childNodes
                    for (index in 0 until children.length) {
                        val child = children.item(index)
                        if (child.nodeType == Node.ELEMENT_NODE) add(describe(child as Element))
                    }
                },
            )
        }

    /** 只输出子节点的原文，避免把父标签自己也带上 */
    private fun innerXml(element: Element): String {
        val writer = StringWriter()
        val transformer = runCatching { TransformerFactory.newInstance().newTransformer() }.getOrNull() ?: return ""
        runCatching { transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes") }
        val children = element.childNodes
        for (index in 0 until children.length) {
            runCatching { transformer.transform(DOMSource(children.item(index)), StreamResult(writer)) }
        }
        return writer.toString()
    }

    private fun attributesOf(element: Element): Map<String, String> {
        val attributes = element.attributes ?: return emptyMap()
        return (0 until attributes.length)
            .mapNotNull { index ->
                val node = attributes.item(index) ?: return@mapNotNull null
                node.nodeName to node.nodeValue.orEmpty()
            }.toMap()
    }

    private fun matches(
        element: Element,
        expected: Map<String, String>,
    ): Boolean = expected.all { (name, value) -> element.getAttribute(name) == value }

    private fun JsonArray.str(index: Int): String = runCatching { get(index).jsonPrimitive.content }.getOrDefault("")

    private fun JsonArray.element(index: Int): JsonElement? = runCatching { get(index) }.getOrNull()

    private fun NodeList.toList(): List<Node> = (0 until length).mapNotNull { item(it) }

    private const val TAG = "PluginXml"
}
