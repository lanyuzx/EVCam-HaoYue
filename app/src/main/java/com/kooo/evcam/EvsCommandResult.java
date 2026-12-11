package com.kooo.evcam;

/** 控制命令必须收到本次请求的退出码，断连/截断/错误字符串都不是成功。 */
public final class EvsCommandResult {
    public final boolean ok;
    public final int exitCode;
    public final String channel;
    public final String output;

    private EvsCommandResult(String channel, int code, String output) {
        this.channel = channel;
        this.exitCode = code;
        this.ok = code == 0;
        this.output = output == null ? "" : output;
    }

    public static EvsCommandResult failure(String channel, Throwable error) {
        return new EvsCommandResult(channel, -1, String.valueOf(error));
    }

    public static EvsCommandResult parse(String channel, String raw, String token) {
        String text = raw == null ? "" : raw.trim();
        int line = text.lastIndexOf('\n');
        String trailer = text.substring(line + 1).trim();
        String prefix = token + ":";
        if (!trailer.startsWith(prefix)) return new EvsCommandResult(channel, -1, text);
        try {
            int code = Integer.parseInt(trailer.substring(prefix.length()));
            return new EvsCommandResult(channel, code, line < 0 ? "" : text.substring(0, line));
        } catch (NumberFormatException e) {
            return new EvsCommandResult(channel, -1, text);
        }
    }

    public boolean confirms(String marker) {
        if (!ok) return false;
        for (String line : output.split("\\r?\\n")) {
            if (marker.equals(line.trim())) return true;
        }
        return false;
    }

    public static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    /** 子 shell 隔离 exit；外层始终打印本次随机尾标记。 */
    public static String wrap(String command, String token) {
        return "sh -c " + shellQuote(command)
                + "; evcam_rc=$?; printf '\\n" + token + ":%s\\n' \"$evcam_rc\"";
    }
}
