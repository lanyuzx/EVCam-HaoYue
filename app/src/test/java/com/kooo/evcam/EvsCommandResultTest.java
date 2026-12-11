package com.kooo.evcam;

import org.junit.Test;
import static org.junit.Assert.*;

/** 实车返回失败字符串而非抛异常：先锁住协议与恢复判据。 */
public class EvsCommandResultTest {
    private static final String TOKEN = "EVCAM_TEST_123";

    private EvsCommandResult parse(String out) {
        return EvsCommandResult.parse("test", out, TOKEN);
    }

    @Test public void connectionFailureIsNotSuccess() {
        assertFalse(parse("(failed: ECONNREFUSED)").ok);
    }
    @Test public void emptyOrTruncatedIsFailure() {
        assertFalse(parse("").ok);
        assertFalse(parse("HOOK_STOPPED\n").ok);
        assertFalse(parse(null).ok);
    }
    @Test public void nonzeroOverridesSuccessText() {
        EvsCommandResult r = parse("HOOK_STOPPED\n" + TOKEN + ":1\n");
        assertFalse(r.ok);
        assertFalse(r.confirms("HOOK_STOPPED"));
        assertEquals(1, r.exitCode);
    }
    @Test public void exitZeroAloneDoesNotConfirmRestore() {
        EvsCommandResult r = parse("\n" + TOKEN + ":0\n");
        assertTrue(r.ok);
        assertFalse(r.confirms("HOOK_STOPPED"));
    }
    @Test public void exactSuccessLineConfirmsRestore() {
        assertTrue(parse("HOOK_STOPPED\n" + TOKEN + ":0\n").confirms("HOOK_STOPPED"));
        assertFalse(parse("not HOOK_STOPPED\n" + TOKEN + ":0\n").confirms("HOOK_STOPPED"));
    }
    @Test public void foreignOrIncompleteTrailerIsRejected() {
        assertFalse(parse("OTHER:0\n").ok);
        assertFalse(parse(TOKEN + ":0\nmore output").ok);
        assertFalse(parse(TOKEN + ":oops\n").ok);
        assertFalse(parse(TOKEN + ":0\n" + TOKEN + ":2\n").ok);
    }
    @Test public void shellQuotePreservesSingleQuotes() {
        assertEquals("'a'\"'\"'b'", EvsCommandResult.shellQuote("a'b"));
        assertEquals("''", EvsCommandResult.shellQuote(""));
    }
    @Test public void failureCannotBeConfirmed() {
        assertFalse(EvsCommandResult.failure("adb", new Exception("offline"))
                .confirms("HOOK_STOPPED"));
    }
}
