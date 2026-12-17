package domlink.ops;

import java.util.ArrayList;
import java.util.List;

/** DomDuel と同じ、改行や色の無い INFO 用の結果行。ID 未指定時は SPEC 通り省略する。 */
public final class OpsCommandLine {
    private OpsCommandLine() {}
    public record Parsed(List<String> args, String requestId) {}
    public static Parsed parse(String[] args) {
        List<String> out = new ArrayList<>();
        String id = null;
        for (String arg : args) {
            if (arg.startsWith("--id=")) {
                if (id != null || !arg.substring(5).matches("[A-Za-z0-9_.:-]{1,128}"))
                    throw new IllegalArgumentException("要求IDが不正です。");
                id = arg.substring(5);
            } else out.add(arg);
        }
        return new Parsed(List.copyOf(out), id);
    }
    public static String line(String requestId, boolean ok, Object result) {
        if (requestId != null && !requestId.matches("[A-Za-z0-9_.:-]{1,128}"))
            throw new IllegalArgumentException("要求IDが不正です。");
        return "[DOMLINK] " + (requestId == null ? "" : requestId + " ") + (ok ? "ok" : "err") + " " + Json.write(result);
    }
}
