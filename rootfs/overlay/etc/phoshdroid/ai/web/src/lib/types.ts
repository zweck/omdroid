export type ToolStatus = 'pending' | 'running' | 'ok' | 'error' | 'denied' | 'stopped';

export type ToolApproval = 'approve' | 'auto' | 'deny' | 'timeout' | 'policy' | 'stopped';

export type ToolDecision = 'approve' | 'deny' | 'auto';

export interface MessageStats {
  tokens?: number;
  completion_tokens?: number;
  ttft_s?: number | null;
  first_token_ms?: number | null;
  tok_per_sec?: number;
  tokens_per_sec?: number;
  total_s?: number;
}

export interface LiveStreamMetrics {
  startedAtMs: number;
  firstTokenAtMs: number | null;
  tokenCount: number;
  tokensPerSec: number;
  ttftMs: number | null;
  step?: number;
}

export interface ServerUserMessage {
  type?: 'user';
  role?: 'user';
  content: string;
  ts?: string;
}

export interface ServerAssistantMessage {
  type?: 'assistant';
  role?: 'assistant';
  content: string;
  ts?: string;
  truncated?: boolean;
  stats?: MessageStats;
}

export interface ServerToolMessage {
  type?: 'tool';
  role?: 'tool';
  id?: string;
  command: string;
  output: string;
  status: ToolStatus;
  exit_code: number | null;
  approval?: ToolApproval;
  cwd?: string;
  why?: string;
  reason?: string;
  root?: boolean;
  protocol_violation?: string;
  ts?: string;
}

export interface ServerNoticeMessage {
  type: 'notice';
  text?: string;
  content?: string;
  ts?: string;
}

export type ServerMessage =
  | ServerUserMessage
  | ServerAssistantMessage
  | ServerToolMessage
  | ServerNoticeMessage;

export interface ChatSummary {
  id: string;
  title: string;
  updated: string;
  message_count?: number;
  auto_run?: boolean;
}

export interface ChatSettings {
  system: string;
  temperature: number;
  max_tokens: number;
  seed: number | null;
}

export const DEFAULT_CHAT_SETTINGS: ChatSettings = {
  system: '',
  temperature: 0,
  max_tokens: 256,
  seed: null,
};

export interface ChatRecord extends ChatSettings {
  id: string;
  title: string;
  created: string;
  updated: string;
  model: string;
  auto_run: boolean;
  messages: ServerMessage[];
}

export interface ModelCatalogueItem {
  id: string;
  name: string;
  arch: string;
  weights_gib: number | null;
  path: string;
  status: string;
  licence: string;
  installed: boolean;
}

/** Where the engine is: loading the model, warm (prefix cached), cold (released after idle), or gone. */
export type EngineState = 'loading' | 'warm' | 'cold' | 'offline';

export interface ModelsResponse {
  models: ModelCatalogueItem[];
  active_model: string | null;
  configured_path: string | null;
  context_length: number | null;
  engine_up: boolean;
  engine_state?: EngineState;
  engine_detail?: string | null;
  warmup_ttft_s?: number | null;
  idle_timeout_s?: number | null;
}

export interface StatusResponse {
  model: string | null;
  engine_state?: EngineState;
  detail?: string | null;
  warmup_ttft_s?: number | null;
  idle_timeout_s?: number | null;
}

export interface UiPrefs {
  agent_intro_seen: boolean;
}

export interface ToolCardState {
  id: string;
  command: string;
  cwd?: string;
  why?: string;
  status: ToolStatus;
  exitCode: number | null;
  output: string;
  approval?: ToolApproval;
  /** True when the model asked for this command to run through the sudo client. */
  root?: boolean;
  protocolViolation?: string;
  deciding?: boolean;
  decisionError?: string;
  decisionExpired?: boolean;
  autoRun?: boolean;
  step?: number;
  ts?: string;
}

export type UiAssistantPart =
  | { kind: 'text'; id: string; text: string; step?: number }
  | { kind: 'tool'; id: string; tool: ToolCardState }
  | { kind: 'notice'; id: string; text: string };

export interface UiMessage {
  id: string;
  role: 'user' | 'assistant';
  createdAt: Date;
  serverIndex?: number;
  userText?: string;
  parts?: UiAssistantPart[];
  truncated?: boolean;
  stats?: MessageStats;
  liveMetrics?: LiveStreamMetrics | null;
  isStreaming?: boolean;
  errorText?: string;
}

export interface StreamChatRequest {
  chat_id?: string;
  prompt?: string;
  system?: string;
  temperature?: number;
  max_tokens?: number;
  seed?: number | null;
  model?: string;
  regenerate?: boolean;
  edit_index?: number;
  agent: boolean;
}
