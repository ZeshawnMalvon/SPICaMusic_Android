package me.spica27.spicamusic.ui.tagedit

import android.app.Activity
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.spica27.spicamusic.R
import me.spica27.spicamusic.artwork.artwork
import me.spica27.spicamusic.common.entity.Song
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.widget.AudioCover
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * 歌曲标签编辑页。
 *
 * 写的是音频文件本身（ID3 / Vorbis / MP4 元数据），不是数据库。
 * 保存成功后会触发单曲重扫，让专辑、排序名、艺人关系和封面缓存全部跟上。
 */
@Composable
fun SongTagEditorScreen(song: Song) {
    val backStack = LocalBackStack.current
    val viewModel: SongTagEditorViewModel =
        koinViewModel(key = "SongTagEditor_${song.mediaStoreId}") { parametersOf(song) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resolver = context.contentResolver

    val audioUri =
        remember(song.mediaStoreId) {
            ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.mediaStoreId)
        }

    val writePermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                viewModel.save()
            } else {
                viewModel.onPermissionDenied()
            }
        }

    LaunchedEffect(state.needsWritePermission) {
        if (!state.needsWritePermission) return@LaunchedEffect
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            viewModel.onPermissionDenied()
            return@LaunchedEffect
        }
        val request =
            runCatching { MediaStore.createWriteRequest(resolver, listOf(audioUri)) }
                .onFailure { viewModel.onPermissionDenied() }
                .getOrNull()
                ?: return@LaunchedEffect
        writePermissionLauncher.launch(
            IntentSenderRequest.Builder(request.intentSender).build(),
        )
    }

    val pickCover =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            viewModel.pickCover(uri)
        }

    LaunchedEffect(state.saved) {
        if (state.saved) backStack.removeLastOrNull()
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
    ) {
        EditorTopBar(
            title = stringResource(R.string.tag_editor_title),
            saving = state.saving,
            canSave = state.dirty && !state.saving,
            onBack = { backStack.removeLastOrNull() },
            onSave = viewModel::save,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        if (state.loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Column
        }
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CoverEditor(
                song = song,
                pickedCover = state.pickedCover,
                cleared = state.coverCleared,
                onPick = { pickCover.launch("image/*") },
                onClear = viewModel::onClearCover,
            )

            TagField(
                label = stringResource(R.string.tag_field_title),
                value = state.title,
                onValueChange = viewModel::onTitle,
            )
            TagField(
                label = stringResource(R.string.tag_field_artist),
                value = state.artists,
                supporting = stringResource(R.string.tag_field_multi_hint),
                onValueChange = viewModel::onArtists,
            )
            TagField(
                label = stringResource(R.string.tag_field_album),
                value = state.album,
                onValueChange = viewModel::onAlbum,
            )
            TagField(
                label = stringResource(R.string.tag_field_album_artist),
                value = state.albumArtists,
                supporting = stringResource(R.string.tag_field_multi_hint),
                onValueChange = viewModel::onAlbumArtists,
            )
            TagField(
                label = stringResource(R.string.tag_field_composer),
                value = state.composers,
                supporting = stringResource(R.string.tag_field_multi_hint),
                onValueChange = viewModel::onComposers,
            )
            TagField(
                label = stringResource(R.string.tag_field_lyricist),
                value = state.lyricists,
                supporting = stringResource(R.string.tag_field_multi_hint),
                onValueChange = viewModel::onLyricists,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NumberField(
                    label = stringResource(R.string.tag_field_year),
                    value = state.year,
                    modifier = Modifier.weight(1.2f),
                    onValueChange = viewModel::onYear,
                )
                NumberField(
                    label = stringResource(R.string.tag_field_track),
                    value = state.trackNumber,
                    modifier = Modifier.weight(1f),
                    onValueChange = viewModel::onTrackNumber,
                )
                NumberField(
                    label = stringResource(R.string.tag_field_disc),
                    value = state.discNumber,
                    modifier = Modifier.weight(1f),
                    onValueChange = viewModel::onDiscNumber,
                )
            }
            SwitchRow(
                title = stringResource(R.string.tag_field_compilation),
                checked = state.isCompilation,
                onCheckedChange = viewModel::onCompilation,
            )
            if (state.hasLyrics) {
                SwitchRow(
                    title = stringResource(R.string.tag_write_lyrics),
                    subtitle = stringResource(R.string.tag_write_lyrics_hint),
                    checked = state.writeLyrics,
                    onCheckedChange = viewModel::onToggleWriteLyrics,
                )
            }
            if (state.errorMessage != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
                LaunchedEffect(state.errorMessage) {
                    // 错误展示后清掉，避免返回再进来时残留
                    kotlinx.coroutines.delay(4_000)
                    viewModel.onErrorShown()
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun EditorTopBar(
    title: String,
    saving: Boolean,
    canSave: Boolean,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (saving) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp).padding(end = 8.dp),
                strokeWidth = 2.dp,
            )
        } else {
            TextButton(onClick = onSave, enabled = canSave) {
                Text(stringResource(R.string.save))
            }
        }
    }
}

@Composable
private fun CoverEditor(
    song: Song,
    pickedCover: CoverImageProcessor.Cover?,
    cleared: Boolean,
    onPick: () -> Unit,
    onClear: () -> Unit,
) {
    val pickedBitmap =
        remember(pickedCover) {
            pickedCover?.bytes?.let { bytes ->
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            }
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(
            modifier = Modifier.size(96.dp).clip(RoundedCornerShape(16.dp)),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            when {
                pickedBitmap != null ->
                    Image(
                        bitmap = pickedBitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                cleared ->
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.size(32.dp),
                        )
                    }
                else ->
                    AudioCover(artwork = song.artwork(), modifier = Modifier.fillMaxSize())
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.tag_cover_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.tag_cover_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onPick) {
                    Text(stringResource(R.string.tag_cover_pick))
                }
                if (!cleared) {
                    TextButton(onClick = onClear) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.tag_cover_clear))
                    }
                }
            }
        }
    }
}

@Composable
private fun TagField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    supporting: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        supportingText = supporting?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun NumberField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
        modifier = modifier.widthIn(min = 72.dp),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
