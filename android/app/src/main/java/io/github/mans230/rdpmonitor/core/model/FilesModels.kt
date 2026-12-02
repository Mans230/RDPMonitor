package io.github.mans230.rdpmonitor.core.model

internal data class TransferRoot(val id: String, val name: String, val canUpload: Boolean)
internal data class TransferLimits(val roots: List<TransferRoot>, val maxBytes: Long, val chunkBytes: Int)
internal data class TransferEntry(val name: String, val path: String, val folder: Boolean, val size: Long?, val etag: String?)
internal data class TransferPage(val entries: List<TransferEntry>, val nextCursor: String?)
internal data class RemoteUpload(val offset: Long, val complete: Boolean)
internal data class StartedUpload(val id: String, val upload: RemoteUpload)
