package com.kooo.evcam.playback;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * 时段分组：把同一天内的录像按上午 / 下午 / 夜间再切一层。
 *
 * <p>回看一天几十条录像时，只按日期分组仍然太长，需要按「大概什么时候」快速定位。
 * 时段边界按国内日常作息取整点：
 * <ul>
 *   <li>夜间 00:00–06:00</li>
 *   <li>上午 06:00–12:00</li>
 *   <li>下午 12:00–18:00</li>
 *   <li>夜间 18:00–24:00</li>
 * </ul>
 *
 * <p>注意夜间的两个区间共用「夜间」这个名字，但同一天里它们会合并成一个时段（key 相同），
 * 展示时仍然是「夜间」一项，只是里面包含凌晨和傍晚的录像。这样比拆成
 * 「凌晨 / 夜间」两项更符合用户「上午下午夜里」的直觉。
 *
 * @param <T> VideoGroup 或 PhotoGroup
 */
public class TimeSlot<T> {

    /** 夜间 */
    public static final int SLOT_NIGHT = 0;
    /** 上午 */
    public static final int SLOT_MORNING = 1;
    /** 下午 */
    public static final int SLOT_AFTERNOON = 2;

    /** 该时段下按时间倒序排列的条目 */
    private final List<T> items = new ArrayList<>();

    private final int slot;
    private boolean expanded = true;

    public TimeSlot(int slot) {
        this.slot = slot;
    }

    /**
     * 根据小时数判定所属时段。
     *
     * @param hourOfDay 0-23
     */
    public static int slotOf(int hourOfDay) {
        if (hourOfDay >= 6 && hourOfDay < 12) {
            return SLOT_MORNING;
        }
        if (hourOfDay >= 12 && hourOfDay < 18) {
            return SLOT_AFTERNOON;
        }
        return SLOT_NIGHT;
    }

    /** 从时间戳判定时段。 */
    public static int slotOf(java.util.Date time) {
        Calendar c = Calendar.getInstance();
        c.setTime(time);
        return slotOf(c.get(Calendar.HOUR_OF_DAY));
    }

    /** 时段显示名。 */
    public static String slotName(int slot) {
        switch (slot) {
            case SLOT_MORNING:
                return "上午";
            case SLOT_AFTERNOON:
                return "下午";
            default:
                return "夜间";
        }
    }

    /** 时段的时间范围说明，显示在标题右侧。 */
    public static String slotRange(int slot) {
        switch (slot) {
            case SLOT_MORNING:
                return "06:00–12:00";
            case SLOT_AFTERNOON:
                return "12:00–18:00";
            default:
                return "18:00–06:00";
        }
    }

    /**
     * 排序权重：上午 → 下午 → 夜间。
     *
     * <p>不按 0/1/2 直接排，是因为用户习惯按「早上到现在」的顺序找录像，
     * 夜间虽然跨越午夜，但在列表里放在最后（当天的"晚间"）更自然。
     */
    public static int orderWeight(int slot) {
        switch (slot) {
            case SLOT_MORNING:
                return 0;
            case SLOT_AFTERNOON:
                return 1;
            default:
                return 2;
        }
    }

    public int getSlot() {
        return slot;
    }

    public String getName() {
        return slotName(slot);
    }

    public String getRange() {
        return slotRange(slot);
    }

    public void addItem(T item) {
        items.add(item);
    }

    public List<T> getItems() {
        return items;
    }

    public int getItemCount() {
        return items.size();
    }

    public boolean isExpanded() {
        return expanded;
    }

    public void toggleExpanded() {
        expanded = !expanded;
    }
}
