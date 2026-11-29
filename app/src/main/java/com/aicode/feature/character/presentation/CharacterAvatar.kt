package com.aicode.feature.character.presentation

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FeatherIcons
import compose.icons.feathericons.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** 头像位图进程内缓存：列表滚动时不重复解码。 */
private val avatarCache = ConcurrentHashMap<String, ImageBitmap>()

/**
 * 角色头像：`avatarUri` 指向本地副本文件时解码显示，否则回退到人形图标。
 * 解码按目标尺寸下采样，避免 4000px 原图直接进内存。
 */
@Composable
fun CharacterAvatar(
    avatarUri: String?,
    size: Dp = 40.dp,
    corner: Dp = 12.dp,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(corner)
    var bitmap by remember(avatarUri) {
        mutableStateOf(avatarUri?.let { avatarCache[it] })
    }

    LaunchedEffect(avatarUri) {
        val path = avatarUri ?: return@LaunchedEffect
        if (avatarCache.containsKey(path)) {
            bitmap = avatarCache[path]
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val file = File(path)
                if (!file.exists()) return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                while (maxEdge / sample > 256) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
            }.getOrNull()
        }
        if (loaded != null) {
            avatarCache[path] = loaded
            bitmap = loaded
        }
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center
    ) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size).clip(shape)
            )
        } else {
            Icon(
                FeatherIcons.User,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.5f)
            )
        }
    }
}

/** 头像文件被替换后清缓存，保证列表立刻显示新图。 */
fun invalidateAvatarCache(path: String?) {
    if (path != null) avatarCache.remove(path)
}
