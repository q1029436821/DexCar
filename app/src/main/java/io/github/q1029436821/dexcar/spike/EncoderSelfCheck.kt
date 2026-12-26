package io.github.q1029436821.dexcar.spike

/**
 * 编码链路自检快照。字段来自 MediaCodec 实际 inputFormat 与编码器状态，
 * 用于在连接日志里直接确认是否走“硬件编码器 + Surface 输入”，
 * 而不是只看我们写入的配置值。
 */
internal data class EncoderSelfCheckInfo(
    val codecName: String?,
    val mime: String,
    val requestedWidth: Int,
    val requestedHeight: Int,
    val requestedFps: Int,
    val actualWidth: Int,
    val actualHeight: Int,
    val actualFps: Int,
    val bitrateKbps: Int,
    val colorFormat: Int,
    val colorReported: Boolean,
    val expectedColorFormat: Int,
    val surfaceValid: Boolean,
    val hardware: Boolean,
    val encoderMode: String,
    val bitrateMode: String = "CBR",
) {
    val surfaceInput: Boolean get() = surfaceValid && colorFormat == expectedColorFormat
    val ok: Boolean get() = !codecName.isNullOrBlank() && surfaceInput && hardware &&
        actualWidth == requestedWidth && actualHeight == requestedHeight && actualFps == requestedFps

    fun line(): String = "ENCODER-SELFCHECK ok=$ok codec=${codecName ?: "none"} mime=$mime " +
        "requested=${requestedWidth}x${requestedHeight}@$requestedFps " +
        "actual=${actualWidth}x${actualHeight}@$actualFps " +
        "bitrate=${bitrateKbps}kbps mode=$bitrateMode " +
        "colorFormat=$colorFormat(reported=$colorReported,expected=$expectedColorFormat) " +
        "surfaceValid=$surfaceValid surfaceInput=$surfaceInput " +
        "hardware=$hardware encoderMode=$encoderMode"
}
