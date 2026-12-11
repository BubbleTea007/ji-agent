package io.github.bubbletea007.ji.ai;

/** Normalized reason why a model turn stopped. */
public enum StopReason {
    STOP("stop"),
    LENGTH("length"),
    TOOL_USE("tool_use"),
    REFUSAL("refusal"),
    ERROR("error"),
    ABORTED("aborted");

    private final String json;

    StopReason(String json) {
        this.json = json;
    }

    public String json() {
        return json;
    }

    public static StopReason from(String value) {
        if (value == null || value.isBlank()) return STOP;
        for (StopReason r : values()) {
            if (r.json.equalsIgnoreCase(value) || r.name().equalsIgnoreCase(value)) return r;
        }
        return STOP;
    }
}
