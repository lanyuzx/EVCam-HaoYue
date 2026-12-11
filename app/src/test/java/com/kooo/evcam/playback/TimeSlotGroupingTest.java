package com.kooo.evcam.playback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Calendar;
import java.util.Date;

/**
 * 回看列表的三层分组：日期 + 星期 → 上午 / 下午 / 夜间 → 具体时间。
 */
public class TimeSlotGroupingTest {

    private static Date at(int hour, int minute) {
        Calendar c = Calendar.getInstance();
        c.set(2026, Calendar.DECEMBER, 12, hour, minute, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTime();
    }

    private static String source(String path) throws Exception {
        File f = new File(path);
        if (!f.exists()) f = new File("app/" + path);
        assertTrue("找不到 " + path, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void morningIsSixToTwelve() {
        assertEquals(TimeSlot.SLOT_MORNING, TimeSlot.slotOf(6));
        assertEquals(TimeSlot.SLOT_MORNING, TimeSlot.slotOf(9));
        assertEquals(TimeSlot.SLOT_MORNING, TimeSlot.slotOf(11));
    }

    @Test
    public void afternoonIsTwelveToEighteen() {
        assertEquals(TimeSlot.SLOT_AFTERNOON, TimeSlot.slotOf(12));
        assertEquals(TimeSlot.SLOT_AFTERNOON, TimeSlot.slotOf(15));
        assertEquals(TimeSlot.SLOT_AFTERNOON, TimeSlot.slotOf(17));
    }

    @Test
    public void nightIsOtherHours() {
        assertEquals(TimeSlot.SLOT_NIGHT, TimeSlot.slotOf(0));
        assertEquals(TimeSlot.SLOT_NIGHT, TimeSlot.slotOf(3));
        assertEquals(TimeSlot.SLOT_NIGHT, TimeSlot.slotOf(5));
        assertEquals(TimeSlot.SLOT_NIGHT, TimeSlot.slotOf(18));
        assertEquals(TimeSlot.SLOT_NIGHT, TimeSlot.slotOf(23));
    }

    @Test
    public void boundaryHoursGoToNextSlot() {
        // 边界值归入后一个时段，避免 06:00 被算成夜间
        assertEquals(TimeSlot.SLOT_MORNING, TimeSlot.slotOf(at(6, 0)));
        assertEquals(TimeSlot.SLOT_AFTERNOON, TimeSlot.slotOf(at(12, 0)));
        assertEquals(TimeSlot.SLOT_NIGHT, TimeSlot.slotOf(at(18, 0)));
    }

    @Test
    public void slotNamesAreChinese() {
        assertEquals("上午", TimeSlot.slotName(TimeSlot.SLOT_MORNING));
        assertEquals("下午", TimeSlot.slotName(TimeSlot.SLOT_AFTERNOON));
        assertEquals("夜间", TimeSlot.slotName(TimeSlot.SLOT_NIGHT));
    }

    @Test
    public void slotOrderIsMorningAfternoonNight() {
        assertTrue(TimeSlot.orderWeight(TimeSlot.SLOT_MORNING)
                < TimeSlot.orderWeight(TimeSlot.SLOT_AFTERNOON));
        assertTrue(TimeSlot.orderWeight(TimeSlot.SLOT_AFTERNOON)
                < TimeSlot.orderWeight(TimeSlot.SLOT_NIGHT));
    }

    @Test
    public void sectionGroupsBySlot() {
        DateSection<String> section = new DateSection<>("2026-12-12", at(0, 0));
        section.addItem("a", at(9, 0));
        section.addItem("b", at(15, 0));
        section.addItem("c", at(22, 0));
        section.addItem("d", at(10, 0));

        assertEquals(3, section.getSlotCount());
        // 上午 → 下午 → 夜间
        assertEquals(TimeSlot.SLOT_MORNING, section.getSlots().get(0).getSlot());
        assertEquals(2, section.getSlots().get(0).getItemCount()); // 9:00 和 10:00
        assertEquals(TimeSlot.SLOT_AFTERNOON, section.getSlots().get(1).getSlot());
        assertEquals(TimeSlot.SLOT_NIGHT, section.getSlots().get(2).getSlot());
        // 扁平列表仍给出全部 4 条
        assertEquals(4, section.getItemCount());
    }

    @Test
    public void removeItemsMustInvalidateCache() {
        DateSection<String> section = new DateSection<>("2026-12-12", at(0, 0));
        section.addItem("a", at(9, 0));
        section.addItem("b", at(15, 0));
        // 先读一次，生成缓存
        assertEquals(2, section.getItemCount());

        java.util.Set<String> remove = new java.util.HashSet<>();
        remove.add("a");
        assertEquals(1, section.removeItems(remove));
        assertEquals("删除后缓存必须失效", 1, section.getItemCount());
        // 上午时段已空，应被清掉
        assertEquals(1, section.getSlotCount());
    }

    @Test
    public void adapterFlattensThreeLevels() throws Exception {
        String src = source("src/main/java/com/kooo/evcam/playback/ExpandableVideoGroupAdapter.java");
        assertTrue("要有时段头类型", src.contains("VIEW_TYPE_SLOT_HEADER"));
        assertTrue("时段头要能渲染", src.contains("item_time_slot_header"));
        assertTrue("扁平化要插入时段头", src.contains("flattenedItems.add(slot)"));
    }

    @Test
    public void sectionHeaderShowsDateAndWeekday() {
        DateSection<String> section = new DateSection<>("2026-12-12", at(12, 0));
        String title = section.getFullDateDisplay();
        assertTrue("标题要含具体日期: " + title, title.contains("2026-12-12"));
        assertTrue("标题要含星期: " + title, title.contains("·"));
    }

    @Test
    public void photoPlaybackKeepsOwnTimeSource() throws Exception {
        String src = source("src/main/java/com/kooo/evcam/playback/PhotoPlaybackFragmentNew.java");
        // 用户明确要求只改视频回看，照片回看必须仍用 captureTime
        assertTrue("照片回看不应改用录像的时间字段",
                src.contains("group.getCaptureTime()"));
    }
}
