package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * liblitecamdev.so 构建期比对结果的解析。
 *
 * <p>{@code probeLiteCamDevSymbols} 任务把比对结论写成 key=value 文本塞进 assets，
 * 这里锁定「文本 -> 界面文案」的解析，避免字段改名或格式变化后静默失效。
 */
public class LiteCamProbeParseTest {

    /** 复刻 AvmColdStartRecovery.field() 的解析。 */
    private static String field(String text, String key) {
        if (text == null) return null;
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && line.substring(0, eq).trim().equals(key)) {
                return line.substring(eq + 1).trim();
            }
        }
        return null;
    }

    /** 复刻 describeKnownLiteCam() 的文案拼装（不含 assets 读取）。 */
    private static String describe(String text) {
        if (text == null) return null;
        String compatible = field(text, "compatible");
        String present = field(text, "symbols_present");
        String required = field(text, "symbols_required");
        String missing = field(text, "missing");
        if (compatible == null) return null;
        if ("true".equals(compatible)) {
            return "构建时比对通过（" + present + "/" + required + " 符号齐全）";
        }
        return "构建时比对不通过（" + present + "/" + required + "，缺 "
                + (missing == null || missing.isEmpty() ? "未知" : missing)
                + "）——本批次采集实现已变，hook 需要适配";
    }

    @Test
    public void compatibleLibraryMatches() {
        String text = "source=liblitecamdev.so\n"
                + "size=202774\n"
                + "symbols_required=2\n"
                + "symbols_present=2\n"
                + "compatible=true\n"
                + "present=_ZTVN3Mtk15LiteCameraFrameE,_ZN3Mtk15LiteCameraFrame12getImgBufferEv\n"
                + "missing=\n";
        assertEquals("构建时比对通过（2/2 符号齐全）", describe(text));
    }

    @Test
    public void incompatibleLibraryNamesMissingSymbols() {
        String text = "source=liblitecamdev.so\n"
                + "size=202704\n"
                + "symbols_required=2\n"
                + "symbols_present=0\n"
                + "compatible=false\n"
                + "present=\n"
                + "missing=_ZTVN3Mtk15LiteCameraFrameE,_ZN3Mtk15LiteCameraFrame12getImgBufferEv\n";
        String s = describe(text);
        assertEquals("构建时比对不通过（0/2，缺 "
                + "_ZTVN3Mtk15LiteCameraFrameE,_ZN3Mtk15LiteCameraFrame12getImgBufferEv"
                + "）——本批次采集实现已变，hook 需要适配", s);
    }

    @Test
    public void noProbeFileShowsNothing() {
        // 没放库就打包：不显示这一行，而不是显示"不兼容"
        assertNull(describe(null));
    }

    @Test
    public void malformedTextIsIgnored() {
        // 字段缺失时不能崩，也不能误报通过
        assertNull(describe("garbage"));
        assertNull(describe("source=liblitecamdev.so\nsize=1\n"));
    }

    @Test
    public void emptyMissingFieldReadsAsUnknown() {
        String text = "compatible=false\nsymbols_present=1\nsymbols_required=2\nmissing=\n";
        assertEquals("构建时比对不通过（1/2，缺 未知）——本批次采集实现已变，hook 需要适配",
                describe(text));
    }
}
