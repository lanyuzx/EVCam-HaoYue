package com.kooo.evcam.playback;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 日期分组模型：同一天的视频/图片聚合成一段，段内再按上午 / 下午 / 夜间切一层。
 *
 * <p>列表呈现三层：
 * <pre>
 *   今天 2026-12-12 · 星期六          46 组
 *     上午  06:00–12:00              12 组
 *       08:31:20   4路   257.4 MB
 *       ...
 *     下午  12:00–18:00              20 组
 *     夜间  18:00–06:00              14 组
 * </pre>
 *
 * <p>{@link #getItems()} 仍然返回「所有组」的扁平列表，保持对全选、统计等调用方兼容；
 * 需要按时段遍历时用 {@link #getSlots()}。
 *
 * @param <T> VideoGroup 或 PhotoGroup
 */
public class DateSection<T> {

    /** 日期字符串，格式为 yyyy-MM-dd */
    private final String dateString;

    /** 日期对象 */
    private final Date date;

    /** 该日期下的时段分组 */
    private final Map<Integer, TimeSlot<T>> slots = new LinkedHashMap<>();

    /** 是否展开 */
    private boolean expanded;

    /** 扁平列表缓存，addItem 时失效 */
    private List<T> flatCache;

    public DateSection(String dateString, Date date) {
        this.dateString = dateString;
        this.date = date;
        this.expanded = isToday(date); // 只有今天默认展开
    }

    /**
     * 判断指定日期是否是今天
     */
    private boolean isToday(Date date) {
        Calendar today = Calendar.getInstance();
        Calendar targetDate = Calendar.getInstance();
        targetDate.setTime(date);

        return today.get(Calendar.YEAR) == targetDate.get(Calendar.YEAR)
                && today.get(Calendar.DAY_OF_YEAR) == targetDate.get(Calendar.DAY_OF_YEAR);
    }

    /**
     * 把一个组加到对应时段。时段顺序固定为 上午 → 下午 → 夜间。
     *
     * @param recordTime 该组的录制开始时间，用于判定时段
     */
    public void addItem(T item, Date recordTime) {
        int slot = TimeSlot.slotOf(recordTime);
        TimeSlot<T> section = slots.get(slot);
        if (section == null) {
            section = new TimeSlot<>(slot);
            slots.put(slot, section);
        }
        section.addItem(item);
        flatCache = null;
    }

    /**
     * 获取该日期下的所有组，按 上午 → 下午 → 夜间 排列。
     */
    public List<T> getItems() {
        if (flatCache == null) {
            List<T> out = new ArrayList<>();
            for (TimeSlot<T> slot : orderedSlots()) {
                out.addAll(slot.getItems());
            }
            flatCache = out;
        }
        return flatCache;
    }

    /**
     * 获取该日期下的时段列表，已按 上午 → 下午 → 夜间 排序。
     */
    public List<TimeSlot<T>> getSlots() {
        return orderedSlots();
    }

    private List<TimeSlot<T>> orderedSlots() {
        List<TimeSlot<T>> list = new ArrayList<>(slots.values());
        list.sort((a, b) -> TimeSlot.orderWeight(a.getSlot()) - TimeSlot.orderWeight(b.getSlot()));
        return list;
    }

    /**
     * 获取组数量
     */
    public int getItemCount() {
        return getItems().size();
    }

    /**
     * 时段数量
     */
    public int getSlotCount() {
        return slots.size();
    }

    /**
     * 从所有时段里移除指定的组（删除文件后刷新列表用）。
     *
     * <p>不能对 {@link #getItems()} 返回的列表直接 removeAll —— 那是个缓存副本，
     * 改它不影响真实数据，删掉的条目会继续留在列表里。
     *
     * @return 实际移除的数量
     */
    public int removeItems(java.util.Collection<T> toRemove) {
        if (toRemove == null || toRemove.isEmpty()) return 0;
        int removed = 0;
        for (TimeSlot<T> slot : slots.values()) {
            List<T> items = slot.getItems();
            int before = items.size();
            items.removeAll(toRemove);
            removed += before - items.size();
        }
        flatCache = null;
        // 清掉空时段，避免日期下出现「上午 0组」这种残项
        slots.entrySet().removeIf(e -> e.getValue().getItemCount() == 0);
        return removed;
    }

    /**
     * 获取日期字符串
     */
    public String getDateString() {
        return dateString;
    }

    /**
     * 获取日期对象
     */
    public Date getDate() {
        return date;
    }

    /**
     * 是否展开
     */
    public boolean isExpanded() {
        return expanded;
    }

    /**
     * 设置展开状态
     */
    public void setExpanded(boolean expanded) {
        this.expanded = expanded;
    }

    /**
     * 切换展开/收起状态
     */
    public void toggleExpanded() {
        this.expanded = !this.expanded;
    }

    /**
     * 获取格式化的日期显示字符串。
     *
     * 统一给出「相对称呼 + 具体日期」。今天/昨天/前天保留口语称呼，但后面始终跟
     * yyyy-MM-dd——回看录像时经常需要确认确切是哪一天，尤其是跨天连续录制。
     */
    public String getFormattedDateDisplay() {
        Calendar today = Calendar.getInstance();
        Calendar targetDate = Calendar.getInstance();
        targetDate.setTime(date);

        // 清除时间部分，只比较日期
        today.set(Calendar.HOUR_OF_DAY, 0);
        today.set(Calendar.MINUTE, 0);
        today.set(Calendar.SECOND, 0);
        today.set(Calendar.MILLISECOND, 0);

        targetDate.set(Calendar.HOUR_OF_DAY, 0);
        targetDate.set(Calendar.MINUTE, 0);
        targetDate.set(Calendar.SECOND, 0);
        targetDate.set(Calendar.MILLISECOND, 0);

        long diffInDays = (today.getTimeInMillis() - targetDate.getTimeInMillis()) / (24 * 60 * 60 * 1000);
        String day = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINESE).format(date);

        if (diffInDays == 0) {
            return "今天 " + day;
        } else if (diffInDays == 1) {
            return "昨天 " + day;
        } else if (diffInDays == 2) {
            return "前天 " + day;
        }
        return day;
    }

    /**
     * 获取星期显示（如「星期六」）。
     */
    public String getDayOfWeek() {
        SimpleDateFormat sdf = new SimpleDateFormat("EEEE", Locale.CHINESE);
        return sdf.format(date);
    }

    /**
     * 获取完整的日期标题：日期 + 星期。
     *
     * 例如「今天 2026-12-12 · 星期六」。具体时间由每条录像自己显示，
     * 不放进标题——否则标题会随选中项变化，反而不好定位。
     */
    public String getFullDateDisplay() {
        return getFormattedDateDisplay() + " · " + getDayOfWeek();
    }
}
