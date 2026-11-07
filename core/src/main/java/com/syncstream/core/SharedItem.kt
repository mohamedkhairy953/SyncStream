package com.syncstream.core

import kotlinx.serialization.Serializable

/**
 * One entry in a shared gallery / playlist (see docs/plan-shareable-content.md, M5).
 * [id] identifies the payload served at `GET /media?id=<id>`; [kind] is the presentation kind
 * ("video", "audio", "image", "pdf", "file"); [title] is the display name; [size] is the payload
 * size in bytes (-1 when unknown).
 */
@Serializable
data class SharedItem(
    val id: String,
    val kind: String,
    val title: String,
    val size: Long = -1L,
)
