import type { JsonObject, JsonValue } from "./host";

export type DashboardRefreshReason = "session" | "llm" | "done" | "manual" | "button";

export interface DashboardContextArgs {
  model: string;
  workspacePath: string;
  workspaceName: string;
  sessionId: string;
  lastInputTokens: number;
  lastOutputTokens: number;
  lastCachedTokens: number;
  totalInputTokens: number;
  totalOutputTokens: number;
  totalCachedTokens: number;
  callCount: number;
  modelDurationMillis: number;
  avgTtfbMillis: number;
  outputTokensPerSecond: number;
  contextUsedTokens: number;
  contextLimitTokens: number;
  userTurnCount: number;
  modelContextTokens: number;
  modelMaxInputTokens: number;
  modelMaxOutputTokens: number;
  modelInputCostUsdPerM: number;
  modelOutputCostUsdPerM: number;
  modelCacheReadCostUsdPerM: number;
  modelSupportsTools: boolean;
  modelSupportsVision: boolean;
  modelSupportsReasoning: boolean;
  messageCount: number;
  agentState: string;
  sessionMode: string;
  reasoningEffort: string;
  refreshReason: DashboardRefreshReason;
}

export interface DashboardCard {
  type: "AdaptiveCard";
  version?: string;
  compact?: JsonValue;
  body: JsonValue[];
}

export interface DashboardRenderArgs {
  kind: "render";
  id: string;
  context: DashboardContextArgs;
}

export interface DashboardActionArgs {
  kind: "action";
  id: string;
  context: DashboardContextArgs;
  action: { id: string };
  formValues: JsonObject;
}

/** dashboard.invoke 调用插件注册的 handler，不是插件可调用的 host 方法。 */
export type DashboardArgs = DashboardRenderArgs | DashboardActionArgs;
export type DashboardHandler = (args: DashboardArgs) => DashboardCard | string | Promise<DashboardCard | string>;

export type ToolbarArgs = {
  slot: "chat.input.toolbar";
  entryId: string;
  sessionId: string;
} & ({ kind?: never } | Pick<DashboardActionArgs, "kind" | "action" | "formValues">);

export interface UiActionResult {
  message?: string;
  card?: DashboardCard;
}

export type ToolbarHandler = (args: ToolbarArgs) => DashboardCard | UiActionResult | Promise<DashboardCard | UiActionResult>;
