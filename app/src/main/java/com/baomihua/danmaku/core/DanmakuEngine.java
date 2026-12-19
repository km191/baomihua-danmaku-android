package com.baomihua.danmaku.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 弹幕排版/调度引擎：与 Android 无关，可在纯 JVM 上跑测试和渲染预览。
 *
 * <p>渲染器每帧把「当前播放时间」喂进来，引擎负责：
 * <ul>
 *   <li>按时间把弹幕分配到轨道，滚动弹幕不重叠、不追尾；</li>
 *   <li>顶部/底部固定弹幕居中显示；</li>
 *   <li>显示区域、字号、速度、密度、合并重复、时间偏移；</li>
 *   <li>跳转/暂停后的重新同步；</li>
 *   <li>按未来一段时间的弹幕密度自动调整滚动速度。</li>
 * </ul>
 * 引擎只算坐标，颜色/描边/阴影/透明度由渲染层负责。
 *
 * <p>滚动弹幕的位置用「累计位移」积分，而不是「当前速度 × 已过时间」：
 * 自动调速时速度会变化，靠积分才能保证弹幕不跳、不重叠、不追尾。
 */
public final class DanmakuEngine {

    /** 文本宽度测量：Android 用 Paint.measureText，JVM 测试用 FontMetrics。 */
    public interface Measurer {
        float measure(String text, float textPx);
    }

    public static final int DENSITY_SPARSE = 0;
    public static final int DENSITY_NORMAL = 1;
    public static final int DENSITY_DENSE = 2;

    /** 自动调速的前瞻窗口：用未来这段时间的弹幕密度决定当前滚动速度。 */
    private static final long ADAPT_WINDOW_MS = 4000L;
    /** 自动调速的平滑时间常数（毫秒）。 */
    private static final float ADAPT_TAU_MS = 800f;
    /** 自动调速相对基准速度的上下限。 */
    private static final float SPEED_MIN_RATIO = 0.75f;
    private static final float SPEED_MAX_RATIO = 1.5f;

    /** 与 Settings 对齐的可调参数。 */
    public static final class Config {
        public float fontPx = 44f;
        public float speed = 1f;
        public float areaRatio = 0.5f;
        /** 从顶部往下排几行；0 表示按 areaRatio 自动。 */
        public int maxRows = 12;
        public int density = DENSITY_NORMAL;
        public boolean scaleWithViewport = true;
        public long timeOffsetMs = 0L;
        public boolean mergeDuplicates = true;
        public boolean allowTop = true;
        public boolean allowBottom = false;
        public int maxTextLength = 120;
        public long fixedDurationMs = 4500L;
        /** 等比缩放基准高度（1080p）。 */
        public float referenceHeightPx = 1080f;
        /** 自动调速：密集时加快、稀疏时放慢（0.75×–1.5×）。 */
        public boolean adaptiveSpeed = true;

        public Config copy() {
            Config c = new Config();
            c.fontPx = fontPx;
            c.speed = speed;
            c.areaRatio = areaRatio;
            c.maxRows = maxRows;
            c.density = density;
            c.scaleWithViewport = scaleWithViewport;
            c.timeOffsetMs = timeOffsetMs;
            c.mergeDuplicates = mergeDuplicates;
            c.allowTop = allowTop;
            c.allowBottom = allowBottom;
            c.maxTextLength = maxTextLength;
            c.fixedDurationMs = fixedDurationMs;
            c.referenceHeightPx = referenceHeightPx;
            c.adaptiveSpeed = adaptiveSpeed;
            return c;
        }
    }

    /** 一帧里的一条可见弹幕。复用对象，避免每帧分配。 */
    public static final class Sprite {
        public String text = "";
        public float x;
        public float baselineY;
        public float textPx;
        public int color = 0xFFFFFF;
        public boolean fixed;
    }

    public static final class Stats {
        public int loaded;
        public int dropped;
        public int active;
        public int currentIndex;
        /** 当前滚动速度相对基准速度的倍数（自动调速）。 */
        public float speedFactor = 1f;

        @Override
        public String toString() {
            return "loaded=" + loaded + " dropped=" + dropped + " active=" + active
                    + " speedFactor=" + speedFactor;
        }
    }

    private static final class Item {
        long timeMs;
        String text;
        int mode;
        int color;
        int repeat = 1;
        /** 文本宽度缓存，避免每帧重新测量；fontPx 变化时失效。 */
        float widthCache;
        float widthFontPx;
    }

    private static final class Active {
        Item item;
        String display;
        int lane;
        float width;
        long spawnMs;
        /** 固定弹幕的结束时间。 */
        long endMs;
        /** 滚动弹幕出生时的累计位移；当前位置 = totalTravel - spawnTravel。 */
        double spawnTravel;
        /** 投放顺序号，重建轨道占用时用它判断同轨哪条更新。 */
        long seq;
        boolean fixed;
        boolean reverse;
    }

    private static final class Lane {
        /** 轨道上最新投放的滚动弹幕（可能已离开屏幕，离开后占用判断自然为真）。 */
        Active scrollActive;
        long fixedEndMs = Long.MIN_VALUE;
    }

    private final Measurer measurer;
    private final Config cfg = new Config();

    private int width = 1080;
    private int height = 1080;
    private float fontPx = 44f;
    private float laneHeight = 60f;
    private int laneCount = 8;
    /** 用户设置对应的基准速度（px/ms）。 */
    private float basePxPerMs = 0.15f;
    /** 当前生效速度（px/ms），自动调速时在基准速度的 0.75×–1.5× 之间变化。 */
    private float currentPxPerMs = 0.15f;
    private boolean speedInitialized;
    private float gapPx = 26f;

    private final List<Item> items = new ArrayList<>();
    private final List<Active> active = new ArrayList<>();
    private final List<Lane> lanes = new ArrayList<>();
    private final List<Sprite> sprites = new ArrayList<>();
    private int cursor;
    private int lookCursor;
    private int lookLaneCount = -1;
    private long nextSeq;
    private double totalTravel;
    private long lastVideoMs = -1L;
    private long dropped;
    private boolean dirtyLanes = true;

    public DanmakuEngine(Measurer measurer) {
        this.measurer = measurer;
    }

    public Config config() {
        return cfg;
    }

    public void applyConfig(Config next) {
        cfg.fontPx = next.fontPx;
        cfg.speed = next.speed;
        cfg.areaRatio = next.areaRatio;
        cfg.maxRows = next.maxRows;
        cfg.density = next.density;
        cfg.scaleWithViewport = next.scaleWithViewport;
        cfg.timeOffsetMs = next.timeOffsetMs;
        cfg.mergeDuplicates = next.mergeDuplicates;
        cfg.allowTop = next.allowTop;
        cfg.allowBottom = next.allowBottom;
        cfg.maxTextLength = next.maxTextLength;
        cfg.fixedDurationMs = next.fixedDurationMs;
        cfg.referenceHeightPx = next.referenceHeightPx;
        cfg.adaptiveSpeed = next.adaptiveSpeed;
        dirtyLanes = true;
        recomputeLayout();
        lookCursor = Math.min(lookCursor, cursor);
        if (lookCursor < 0) {
            lookCursor = 0;
        }
    }

    public void setViewport(int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        if (w == width && h == height) {
            return;
        }
        width = w;
        height = h;
        active.clear();
        sprites.clear();
        dirtyLanes = true;
        recomputeLayout();
        lookLaneCount = laneCount;
    }

    public int viewportWidth() {
        return width;
    }

    public int viewportHeight() {
        return height;
    }

    private void recomputeLayout() {
        float oldFontPx = fontPx;
        fontPx = cfg.fontPx;
        if (cfg.scaleWithViewport && cfg.referenceHeightPx > 0) {
            fontPx = cfg.fontPx * (height / cfg.referenceHeightPx);
        }
        fontPx = Math.max(10f, Math.min(fontPx, height * 0.16f));
        laneHeight = fontPx * 1.32f;
        int fitRows = Math.max(1, (int) (height / laneHeight));
        int areaRows;
        if (cfg.maxRows > 0) {
            // 行数模式：固定从顶部往下排 N 行，屏幕放不下就取能放下的最大行数。
            areaRows = Math.min(cfg.maxRows, fitRows);
        } else {
            int areaHeight = Math.max(1, (int) (height * clamp(cfg.areaRatio, 0.15f, 1f)));
            areaRows = Math.max(1, (int) (areaHeight / laneHeight));
        }
        laneCount = Math.max(1, Math.min(areaRows, fitRows));
        float durationSec = 9.0f / Math.max(0.3f, Math.min(cfg.speed, 3.0f));
        basePxPerMs = width / (durationSec * 1000f);
        gapPx = fontPx * 0.65f;
        if (!speedInitialized) {
            currentPxPerMs = basePxPerMs;
            speedInitialized = true;
        }
        if (!cfg.adaptiveSpeed) {
            currentPxPerMs = basePxPerMs;
        }
        lookLaneCount = laneCount;

        // 重建轨道占用：保留在屏弹幕，避免改设置后轨道占用丢失导致重叠。
        lanes.clear();
        for (int i = 0; i < laneCount; i++) {
            lanes.add(new Lane());
        }
        boolean fontChanged = Math.abs(fontPx - oldFontPx) > 1e-4f;
        for (int i = active.size() - 1; i >= 0; i--) {
            Active a = active.get(i);
            if (a.lane >= laneCount) {
                active.remove(i);
                continue;
            }
            if (fontChanged) {
                a.width = widthOf(a.item);
            }
            Lane lane = lanes.get(a.lane);
            if (a.fixed) {
                if (a.endMs > lane.fixedEndMs) {
                    lane.fixedEndMs = a.endMs;
                }
            } else if (lane.scrollActive == null || a.seq > lane.scrollActive.seq) {
                lane.scrollActive = a;
            }
        }
        dirtyLanes = false;
    }

    /** 装载一批弹幕：过滤、合并重复、按时间排序。 */
    public void load(List<Danmaku> list) {
        items.clear();
        active.clear();
        sprites.clear();
        cursor = 0;
        lookCursor = 0;
        nextSeq = 0;
        totalTravel = 0;
        currentPxPerMs = basePxPerMs;
        speedInitialized = true;
        lastVideoMs = -1L;
        dropped = 0;
        if (list == null || list.isEmpty()) {
            return;
        }
        List<Danmaku> sorted = new ArrayList<>(list);
        Collections.sort(sorted);
        String lastKey = null;
        long lastKeyTime = 0;
        for (Danmaku d : sorted) {
            if (d == null || d.text.trim().isEmpty()) {
                continue;
            }
            String text = d.text.trim();
            if (text.length() > cfg.maxTextLength) {
                text = text.substring(0, cfg.maxTextLength) + "…";
            }
            if (cfg.mergeDuplicates) {
                String key = text.replaceAll("\\s+", "");
                if (key.equals(lastKey) && d.timeMs - lastKeyTime <= 8000L) {
                    Item prev = items.get(items.size() - 1);
                    prev.repeat++;
                    lastKeyTime = d.timeMs;
                    continue;
                }
                lastKey = key;
                lastKeyTime = d.timeMs;
            }
            Item it = new Item();
            it.timeMs = d.timeMs;
            it.text = text;
            it.mode = d.mode;
            it.color = d.color;
            items.add(it);
        }
    }

    public int loadedCount() {
        return items.size();
    }

    /** 跳转后重新同步：清屏，并把游标移到当前时间之后的第一条。 */
    public void syncTo(long videoMs) {
        active.clear();
        sprites.clear();
        for (Lane lane : lanes) {
            lane.scrollActive = null;
            lane.fixedEndMs = Long.MIN_VALUE;
        }
        cursor = lowerBound(videoMs);
        lookCursor = cursor;
        lookLaneCount = laneCount;
        totalTravel = 0;
        lastVideoMs = videoMs;
    }

    private int lowerBound(long videoMs) {
        int lo = 0;
        int hi = items.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (items.get(mid).timeMs + cfg.timeOffsetMs < videoMs) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * 每帧推进。{@code videoMs} 是播放器的当前播放位置；
     * 时间倒退超过 1.5 秒或前进超过 1.8 秒才视为跳转/卡顿，重新同步。
     * 阈值放宽是为了让采样抖动、暂停/恢复的一次对齐或偶发掉帧不至于把整屏弹幕清掉。
     */
    public void frame(long videoMs) {
        if (dirtyLanes) {
            recomputeLayout();
        }
        if (lastVideoMs < 0) {
            syncTo(videoMs);
            return;
        }
        long delta = videoMs - lastVideoMs;
        if (delta == 0L && !active.isEmpty()) {
            return;
        }
        if (delta < -1500L || delta > 1800L) {
            syncTo(videoMs);
            return;
        }
        lastVideoMs = videoMs;
        step(videoMs, delta);
    }

    private void step(long videoMs, long delta) {
        // 1. 按弹幕密度调整滚动速度
        updateAdaptiveSpeed(videoMs, delta);
        if (delta != 0L) {
            totalTravel += delta * currentPxPerMs;
        }

        // 2. 移除已经离开屏幕的
        for (int i = active.size() - 1; i >= 0; i--) {
            Active a = active.get(i);
            boolean done = a.fixed
                    ? videoMs >= a.endMs
                    : (float) (totalTravel - a.spawnTravel) >= width + a.width;
            if (done) {
                Active last = active.remove(active.size() - 1);
                if (i < active.size()) {
                    active.set(i, last);
                }
            }
        }

        // 3. 投放到期弹幕
        int maxActive = maxActiveForDensity();
        while (cursor < items.size()) {
            Item it = items.get(cursor);
            long due = it.timeMs + cfg.timeOffsetMs;
            if (due > videoMs) {
                break;
            }
            cursor++;
            if (lookCursor < cursor) {
                lookCursor = cursor;
            }
            if (active.size() >= maxActive && !isFixed(it)) {
                dropped++;
                continue;
            }
            if (!spawn(it, videoMs)) {
                dropped++;
            }
        }

        // 4. 生成坐标（复用 Sprite 对象，避免每帧分配）
        for (int i = 0; i < active.size(); i++) {
            Active a = active.get(i);
            Sprite s;
            if (i < sprites.size()) {
                s = sprites.get(i);
            } else {
                s = new Sprite();
                sprites.add(s);
            }
            s.text = a.display;
            s.color = a.item.color;
            s.textPx = fontPx;
            s.fixed = a.fixed;
            if (a.fixed) {
                s.x = (width - a.width) / 2f;
            } else {
                float travelled = (float) (totalTravel - a.spawnTravel);
                if (a.reverse) {
                    s.x = -a.width + travelled;
                } else {
                    s.x = width - travelled;
                }
            }
            s.baselineY = Math.min(a.lane, laneCount - 1) * laneHeight + fontPx;
        }
        while (sprites.size() > active.size()) {
            sprites.remove(sprites.size() - 1);
        }
    }

    /**
     * 自动调速：统计未来 {@link #ADAPT_WINDOW_MS} 内要出现的滚动弹幕，
     * 用「它们需要的总通行时间 / 可用轨道数」估算所需速度，与基准速度做平滑混合。
     * 稀疏时放慢（下限 0.75×），密集时加快（上限 1.5×），减少轨道占满导致的丢弹幕。
     */
    private void updateAdaptiveSpeed(long videoMs, long delta) {
        float base = basePxPerMs;
        if (!cfg.adaptiveSpeed) {
            currentPxPerMs = base;
            return;
        }
        if (lookLaneCount != laneCount) {
            lookCursor = cursor;
            lookLaneCount = laneCount;
        }
        if (lookCursor < cursor) {
            lookCursor = cursor;
        }
        if (lookCursor >= items.size()) {
            currentPxPerMs = base * SPEED_MIN_RATIO;
            return;
        }
        while (lookCursor < items.size()) {
            Item it = items.get(lookCursor);
            long due = it.timeMs + cfg.timeOffsetMs;
            if (due >= videoMs) {
                break;
            }
            lookCursor++;
        }
        int count = 0;
        float widthSum = 0f;
        long windowEnd = videoMs + ADAPT_WINDOW_MS;
        for (int i = lookCursor; i < items.size(); i++) {
            Item it = items.get(i);
            long due = it.timeMs + cfg.timeOffsetMs;
            if (due > windowEnd) {
                break;
            }
            if (isFixed(it)) {
                continue;
            }
            count++;
            widthSum += widthOf(it);
        }
        float target;
        if (count <= 0 || laneCount <= 0) {
            target = base * SPEED_MIN_RATIO;
        } else {
            float avgW = widthSum / count;
            float ratePerSec = count * 1000f / ADAPT_WINDOW_MS;
            // 需要的速度（px/s）换算成 px/ms，才能和 base 比较
            float needed = ratePerSec * (avgW + gapPx) / laneCount / 1000f;
            target = clamp(needed, base * SPEED_MIN_RATIO, base * SPEED_MAX_RATIO);
        }
        if (delta > 0L) {
            float alpha = 1f - (float) Math.exp(-delta / ADAPT_TAU_MS);
            currentPxPerMs += (target - currentPxPerMs) * alpha;
        }
        currentPxPerMs = clamp(currentPxPerMs, base * SPEED_MIN_RATIO, base * SPEED_MAX_RATIO);
    }

    /** 弹幕显示文本的宽度，按字号缓存。 */
    private float widthOf(Item it) {
        if (it.widthCache > 0f && it.widthFontPx == fontPx) {
            return it.widthCache;
        }
        String display = it.repeat > 1 ? it.text + " ×" + it.repeat : it.text;
        float w = Math.max(1f, measurer.measure(display, fontPx));
        it.widthCache = w;
        it.widthFontPx = fontPx;
        return w;
    }

    private int maxActiveForDensity() {
        switch (cfg.density) {
            case DENSITY_SPARSE:
                return 24;
            case DENSITY_DENSE:
                return 140;
            default:
                return 64;
        }
    }

    private boolean isFixed(Item it) {
        return it.mode == Danmaku.MODE_TOP || it.mode == Danmaku.MODE_BOTTOM;
    }

    private boolean spawn(Item it, long nowMs) {
        boolean fixed = isFixed(it);
        if (fixed && it.mode == Danmaku.MODE_TOP && !cfg.allowTop) {
            return false;
        }
        if (fixed && it.mode == Danmaku.MODE_BOTTOM && !cfg.allowBottom) {
            return false;
        }
        String display = it.repeat > 1 ? it.text + " ×" + it.repeat : it.text;
        float w = widthOf(it);
        if (w > width * 1.6f) {
            return false;
        }
        int lane = pickLane(it.mode, nowMs, w);
        if (lane < 0) {
            return false;
        }
        Active a = new Active();
        a.item = it;
        a.display = display;
        a.lane = lane;
        a.width = w;
        a.spawnMs = nowMs;
        a.fixed = fixed;
        a.reverse = it.mode == Danmaku.MODE_REVERSE;
        if (fixed) {
            a.endMs = nowMs + cfg.fixedDurationMs;
            lanes.get(lane).fixedEndMs = Math.max(lanes.get(lane).fixedEndMs, a.endMs);
        } else {
            a.spawnTravel = totalTravel;
            a.seq = ++nextSeq;
            lanes.get(lane).scrollActive = a;
        }
        active.add(a);
        return true;
    }

    private int pickLane(int mode, long nowMs, float w) {
        if (mode == Danmaku.MODE_BOTTOM) {
            for (int i = laneCount - 1; i >= 0; i--) {
                if (laneFree(i, nowMs, w)) {
                    return i;
                }
            }
            return -1;
        }
        for (int i = 0; i < laneCount; i++) {
            if (laneFree(i, nowMs, w)) {
                return i;
            }
        }
        return -1;
    }

    private boolean laneFree(int index, long nowMs, float w) {
        Lane lane = lanes.get(index);
        if (lane.fixedEndMs > nowMs) {
            return false;
        }
        Active prev = lane.scrollActive;
        if (prev == null) {
            return true;
        }
        // 上一条的尾巴必须已经离开右边缘，且新弹幕不会追上它。
        // 用累计位移判断，自动调速改变速度时依然成立。
        double travelled = totalTravel - prev.spawnTravel;
        return travelled >= prev.width + gapPx;
    }

    public int size() {
        return Math.min(sprites.size(), active.size());
    }

    /** 当前可用轨道数（= 弹幕行数）。 */
    public int laneCount() {
        return laneCount;
    }

    public Sprite spriteAt(int index) {
        return sprites.get(index);
    }

    public Stats stats() {
        Stats s = new Stats();
        s.loaded = items.size();
        s.dropped = (int) Math.min(Integer.MAX_VALUE, dropped);
        s.active = active.size();
        s.currentIndex = cursor;
        s.speedFactor = basePxPerMs > 0f ? currentPxPerMs / basePxPerMs : 1f;
        return s;
    }

    /** 清屏但保留装载的数据（例如暂停显示开关）。 */
    public void clearScreen() {
        active.clear();
        sprites.clear();
        for (Lane lane : lanes) {
            lane.scrollActive = null;
            lane.fixedEndMs = Long.MIN_VALUE;
        }
    }

    /** 当前时间点附近的下一条弹幕时间，用于判断是否还有内容。 */
    public long nextDueMs() {
        if (cursor >= items.size()) {
            return -1L;
        }
        return items.get(cursor).timeMs;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
