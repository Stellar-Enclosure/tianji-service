package top.egon.cola.platform.tianji.agent.server.integration.live;

import java.util.concurrent.atomic.AtomicInteger;

import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiWorkspaceService.WorkspaceException;

/** A single per-turn budget shared by direct scripts, skill scripts and project operations. */
final class TianjiSandboxBudget {
    private final AtomicInteger remaining;
    private final int timeoutSeconds;

    TianjiSandboxBudget(int maxToolCalls, int timeoutSeconds) {
        if (maxToolCalls < 1 || maxToolCalls > 50 || timeoutSeconds < 1 || timeoutSeconds > 60) {
            throw new IllegalArgumentException("Invalid sandbox policy limits");
        }
        remaining = new AtomicInteger(maxToolCalls);
        this.timeoutSeconds = timeoutSeconds;
    }

    void consume() {
        if (remaining.getAndUpdate(value -> Math.max(0, value - 1)) <= 0) {
            throw new WorkspaceException("TOOL_BUDGET_EXCEEDED", "Sandbox tool call limit has been reached");
        }
    }

    int timeoutSeconds() {
        return timeoutSeconds;
    }
}
