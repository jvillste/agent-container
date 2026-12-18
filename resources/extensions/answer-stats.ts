import type { ExtensionAPI, ExtensionContext } from "@earendil-works/pi-coding-agent";

const STATUS_KEY = "answer-duration";

function formatDuration(totalSeconds: number): string {
  const wholeSeconds = Math.floor(totalSeconds);
  const hours = Math.floor(wholeSeconds / 3600);
  const minutes = Math.floor((wholeSeconds % 3600) / 60);
  const seconds = wholeSeconds % 60;
  return hours > 0 ? `${hours}h ${minutes}m ${seconds}s` : `${minutes}m ${seconds}s`;
}

export default function (pi: ExtensionAPI) {
  let startedAt: number | null = null;
  let generatedTokens = 0;
  let inputTokens = 0;
  let durationTimer: ReturnType<typeof setInterval> | null = null;

  const stopDurationTimer = (ctx: ExtensionContext) => {
    if (durationTimer !== null) {
      clearInterval(durationTimer);
      durationTimer = null;
    }
    if (ctx.hasUI) {
      ctx.ui.setStatus(STATUS_KEY, undefined);
    }
  };

  pi.on("agent_start", (_event, ctx) => {
    if (startedAt === null) startedAt = Date.now();

    if (ctx.hasUI && durationTimer === null) {
      const updateDuration = () => {
        if (startedAt === null) return;
        const elapsedSeconds = (Date.now() - startedAt) / 1000;
        ctx.ui.setStatus(STATUS_KEY, `Answering... ${formatDuration(elapsedSeconds)}`);
      };
      updateDuration();
      durationTimer = setInterval(updateDuration, 1000);
    }
  });

  pi.on("agent_end", (event) => {
    for (const message of event.messages) {
      if (message.role === "assistant" && message.usage) {
        generatedTokens += message.usage.output;
        inputTokens += message.usage.input;
      }
    }
  });

  pi.on("agent_settled", (_event, ctx) => {
    stopDurationTimer(ctx);
    if (startedAt === null) return;
    const elapsedMs = Date.now() - startedAt;
    startedAt = null;

    const totalSeconds = elapsedMs / 1000;
    const outputTokensPerSecond = totalSeconds > 0 ? generatedTokens / totalSeconds : 0;
    const inputTokensPerSecond = totalSeconds > 0 ? inputTokens / totalSeconds : 0;
    const duration = formatDuration(totalSeconds);
    const summary = `Answered in ${duration} • ${inputTokens} input tokens (${Math.round(inputTokensPerSecond)} tok/s) • ${generatedTokens} output tokens (${Math.round(outputTokensPerSecond)} tok/s)`;
    generatedTokens = 0;
    inputTokens = 0;
    if (ctx.hasUI) {
      ctx.ui.notify(summary, "info");
    }
  });

  pi.on("session_shutdown", (_event, ctx) => {
    stopDurationTimer(ctx);
  });
}
