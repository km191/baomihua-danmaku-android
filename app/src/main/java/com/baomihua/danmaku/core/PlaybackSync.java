package com.baomihua.danmaku.core;

/**
 * 播放器进度上报的校准逻辑（纯 Java，可在 JVM 上单测）。
 *
 * <p>Android 的 {@code PlaybackState.getPosition()} 是播放器最后一次上报的位置，
 * 有些播放器只按整秒（甚至更粗）更新，且有轻微抖动。策略：
 * <ul>
 *   <li>偏差超过 {@link #HARD_SYNC_MS} 视为用户拖动进度条：直接硬同步；</li>
 *   <li>偏差在死区 {@link #DEADBAND_MS} 内视为抖动，不修正；</li>
 *   <li>超出死区但不到硬同步阈值时，按误差的 {@link #GAIN_PERCENT}% 平滑修正，
 *       单次最多 {@link #MAX_STEP_MS}，让弹幕慢慢追上播放器而不是一顿一顿地跳；</li>
 *   <li>上报值落在整秒边界时（整秒量化），按区间中点补偿约半秒，避免弹幕整体偏晚。</li>
 * </ul>
 */
public final class PlaybackSync {

    /** 偏差超过这个值才认为是用户跳转，直接硬同步。 */
    public static final long HARD_SYNC_MS = 2500L;
    /** 死区：这个范围内的误差当作抖动，不修正。 */
    public static final long DEADBAND_MS = 120L;
    /** 单次校准的最大滑动步长（毫秒）。 */
    public static final long MAX_STEP_MS = 100L;
    /** 超出死区的误差按这个比例修正。 */
    public static final int GAIN_PERCENT = 10;
    /** 整秒量化的判定粒度。 */
    private static final int QUANTUM_MS = 1000;

    /** 一次校准的结果。 */
    public static final class Result {
        /** 新的本地时钟锚点（播放位置，毫秒）。 */
        public long anchorPos;
        /** true 表示发生了硬同步（跳转）。 */
        public boolean hardSync;
        /** 本次相对外推位置的修正量（毫秒）。 */
        public long correctionMs;
    }

    private long ema;

    /** 清空误差估计（跳转、手动校准后调用）。 */
    public void reset() {
        ema = 0L;
    }

    /** 当前平滑后的误差估计（毫秒），供调试/测试。 */
    public long errorEstimateMs() {
        return ema;
    }

    /** 整秒量化的中点补偿：上报值在整秒边界时加半秒。 */
    public static long quantizationMid(long reported) {
        return reported % QUANTUM_MS == 0L ? QUANTUM_MS / 2L : 0L;
    }

    /** 开始播放/恢复播放时的对齐位置：整秒量化时取区间中点。 */
    public static long initialAnchor(long reported) {
        long r = Math.max(0L, reported);
        return r + quantizationMid(r);
    }

    /**
     * 正常播放中的一次采样校准。
     *
     * @param reported  播放器上报的位置（毫秒）
     * @param predicted 本地时钟外推出的位置（毫秒）
     */
    public Result onPlaying(long reported, long predicted) {
        Result out = new Result();
        long r = Math.max(0L, reported);
        if (Math.abs(r - predicted) > HARD_SYNC_MS) {
            // 真正的拖动进度条：硬同步，引擎会跟着清屏重排。
            ema = 0L;
            out.anchorPos = initialAnchor(r);
            out.hardSync = true;
            return out;
        }
        long diff = r + quantizationMid(r) - predicted;
        ema = (ema * 3L + diff) / 4L;
        long correction = 0L;
        if (Math.abs(ema) > DEADBAND_MS) {
            correction = ema * GAIN_PERCENT / 100L;
            correction = Math.max(-MAX_STEP_MS, Math.min(MAX_STEP_MS, correction));
        }
        out.anchorPos = Math.max(0L, predicted + correction);
        out.correctionMs = correction;
        return out;
    }
}
