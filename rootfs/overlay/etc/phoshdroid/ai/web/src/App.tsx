import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AssistantRuntimeProvider,
  useExternalStoreRuntime,
  type AppendMessage,
  type ThreadMessageLike,
} from '@assistant-ui/react';
import {
  DEFAULT_CHAT_SETTINGS,
  type ChatRecord,
  type ChatSettings,
  type ChatSummary,
  type EngineState,
  type ModelsResponse,
  type StreamChatRequest,
  type ToolCardState,
  type ToolDecision,
  type UiMessage,
} from './lib/types.ts';
import {
  ApiError,
  createChat,
  deleteChat,
  fetchModels,
  fetchPrefs,
  fetchStatus,
  getChat,
  listChats,
  patchChat,
  stopAgentRun,
  streamChatTurn,
  submitAgentDecision,
  updatePrefs,
} from './lib/api.ts';
import {
  buildTimelineFromServerMessages,
  createLiveTurnState,
  reduceLiveTurn,
  type LiveTurnState,
} from './lib/timeline.ts';
import {
  applyToolDecisionAccepted,
  applyToolDecisionFailed,
  markToolDecisionPending,
} from './lib/toolState.ts';
import {
  buildJsonExport,
  buildMarkdownExport,
  copyToClipboard,
  slugifyFilename,
  triggerFileDownload,
} from './lib/export.ts';
import { readSidebarPref, writeSidebarPref } from './lib/storage.ts';
import { Sidebar } from './components/Sidebar.tsx';
import { HeaderBar } from './components/HeaderBar.tsx';
import { AutoRunBanner } from './components/AutoRunBanner.tsx';
import { ChatThread, ThreadCallbacksContext } from './components/ChatThread.tsx';
import { SettingsDialog } from './components/SettingsDialog.tsx';
import { AgentIntroDialog } from './components/AgentIntroDialog.tsx';

const NARROW_BREAKPOINT_PX = 900;

function checkIsNarrow(): boolean {
  return typeof window !== 'undefined' && window.innerWidth <= NARROW_BREAKPOINT_PX;
}

function extractAppendText(msg: AppendMessage): string {
  return msg.content
    .filter((p): p is { type: 'text'; text: string } => p.type === 'text')
    .map((p) => p.text)
    .join('\n')
    .trim();
}

function convertUiMessage(msg: UiMessage): ThreadMessageLike {
  if (msg.role === 'user') {
    return {
      id: msg.id,
      role: 'user',
      createdAt: msg.createdAt,
      content: [{ type: 'text', text: msg.userText ?? '' }],
      metadata: {
        custom: { serverIndex: msg.serverIndex },
      },
    };
  }

  const contentParts: Array<
    | { type: 'text'; text: string }
    | { type: 'data-notice'; id: string; data: { text: string } }
    | {
        type: 'tool-call';
        toolCallId: string;
        toolName: string;
        args: Record<string, string>;
        result?: Record<string, unknown>;
        isError?: boolean;
      }
  > = [];

  for (const part of msg.parts ?? []) {
    if (part.kind === 'text') {
      if (part.text.trim().length > 0) {
        contentParts.push({ type: 'text', text: part.text });
      }
    } else if (part.kind === 'notice') {
      contentParts.push({
        type: 'data-notice',
        id: part.id,
        data: { text: part.text },
      });
    } else if (part.kind === 'tool') {
      const t = part.tool;
      const args: Record<string, string> = { command: t.command };
      if (t.cwd) args.cwd = t.cwd;
      if (t.why) args.why = t.why;
      const isFinal =
        t.status === 'ok' ||
        t.status === 'error' ||
        t.status === 'denied' ||
        t.status === 'stopped';
      contentParts.push({
        type: 'tool-call',
        toolCallId: t.id,
        toolName: 'shell',
        args,
        result: isFinal
          ? {
              status: t.status,
              exitCode: t.exitCode,
              output: t.output,
              approval: t.approval,
            }
          : undefined,
        isError: t.status === 'error' || t.status === 'denied',
      });
    }
  }

  return {
    id: msg.id,
    role: 'assistant',
    createdAt: msg.createdAt,
    content: contentParts,
    status: msg.isStreaming
      ? { type: 'running' }
      : msg.truncated
        ? { type: 'incomplete', reason: 'cancelled' }
        : { type: 'complete', reason: 'stop' },
    metadata: {
      custom: {
        truncated: Boolean(msg.truncated),
      },
    },
  };
}

export const App: React.FC = () => {
  const [isNarrow, setIsNarrow] = useState<boolean>(checkIsNarrow);
  const [sidebarOpen, setSidebarOpen] = useState<boolean>(() => {
    const narrow = checkIsNarrow();
    return narrow ? false : readSidebarPref(true);
  });

  const [chats, setChats] = useState<ChatSummary[]>([]);
  const [activeChat, setActiveChat] = useState<ChatRecord | null>(null);
  const [timeline, setTimeline] = useState<UiMessage[]>([]);
  const [draftSettings, setDraftSettings] = useState<ChatSettings>(DEFAULT_CHAT_SETTINGS);

  const [modelsData, setModelsData] = useState<ModelsResponse | null>(null);
  const [engineModel, setEngineModel] = useState<string | null>(null);
  const [engineOnline, setEngineOnline] = useState<boolean>(false);
  const [engineState, setEngineState] = useState<EngineState>('loading');
  const [selectedModel, setSelectedModel] = useState<string>('');

  const [agentMode, setAgentMode] = useState<boolean>(false);
  const [agentIntroSeen, setAgentIntroSeen] = useState<boolean>(false);
  const [agentIntroOpen, setAgentIntroOpen] = useState<boolean>(false);

  const [settingsOpen, setSettingsOpen] = useState<boolean>(false);
  const [savingSettings, setSavingSettings] = useState<boolean>(false);
  const [disablingAutoRun, setDisablingAutoRun] = useState<boolean>(false);
  const [isStreaming, setIsStreaming] = useState<boolean>(false);
  const [bannerError, setBannerError] = useState<string | null>(null);

  const abortControllerRef = useRef<AbortController | null>(null);
  const activeRunIdRef = useRef<string | undefined>(undefined);
  const activeStreamChatIdRef = useRef<string | undefined>(undefined);
  const abortedByUserRef = useRef<boolean>(false);
  const liveTurnRef = useRef<LiveTurnState | null>(null);

  // Track narrow vs desktop viewport cleanly at 900px.
  useEffect(() => {
    const onResize = () => {
      const narrow = checkIsNarrow();
      setIsNarrow((prev) => {
        if (prev !== narrow) {
          setSidebarOpen(narrow ? false : readSidebarPref(true));
        }
        return narrow;
      });
    };
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, []);

  const handleToggleSidebar = useCallback(() => {
    setSidebarOpen((prev) => {
      const next = !prev;
      if (!checkIsNarrow()) {
        writeSidebarPref(next);
      }
      return next;
    });
  }, []);

  const refreshChatsList = useCallback(async (): Promise<ChatSummary[]> => {
    try {
      const items = await listChats();
      setChats(items);
      return items;
    } catch {
      return [];
    }
  }, []);

  const loadChatById = useCallback(async (chatId: string) => {
    try {
      const record = await getChat(chatId);
      setActiveChat(record);
      setTimeline(buildTimelineFromServerMessages(record.id, record.messages));
      if (record.model) {
        setSelectedModel(record.model);
      }
      setBannerError(null);
    } catch (err) {
      setBannerError(err instanceof Error ? err.message : 'Failed to load conversation.');
    }
  }, []);

  const refreshStatusAndModels = useCallback(async () => {
    const [modelsRes, statusRes] = await Promise.allSettled([fetchModels(), fetchStatus()]);
    if (modelsRes.status === 'fulfilled') {
      const m = modelsRes.value;
      setModelsData(m);
      setEngineOnline(Boolean(m.engine_up) || m.engine_state === 'cold');
      setEngineState(m.engine_state ?? (m.engine_up ? 'warm' : 'offline'));
      if (m.active_model) {
        setEngineModel(m.active_model);
      }
      setSelectedModel((prev) => {
        if (prev) return prev;
        const installed = m.models.find((item) => item.installed);
        return installed?.id ?? m.active_model ?? m.models[0]?.id ?? '';
      });
    }
    if (statusRes.status === 'fulfilled') {
      // A cold engine still answers /api/status 200: the chat is usable, the next message reloads it.
      setEngineOnline(true);
      if (statusRes.value.engine_state) {
        setEngineState(statusRes.value.engine_state);
      }
      if (statusRes.value.model) {
        setEngineModel(statusRes.value.model);
      }
    } else if (modelsRes.status !== 'fulfilled') {
      setEngineOnline(false);
      setEngineState('offline');
    }
  }, []);

  // Initial load: chats, prefs, models, status.
  useEffect(() => {
    let cancelled = false;
    void (async () => {
      const [prefs, chatItems] = await Promise.all([
        fetchPrefs(),
        listChats().catch(() => [] as ChatSummary[]),
        refreshStatusAndModels(),
      ]);
      if (cancelled) return;
      setAgentIntroSeen(Boolean(prefs.agent_intro_seen));
      setChats(chatItems);
      if (chatItems.length > 0) {
        await loadChatById(chatItems[0].id);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [loadChatById, refreshStatusAndModels]);

  // Poll while the engine is loading or cold, and slowly while warm: the proxy releases an idle
  // engine after fifteen minutes and the status line has to follow it.
  useEffect(() => {
    const period = engineState === 'warm' ? 30000 : 4000;
    const timer = window.setInterval(() => {
      void refreshStatusAndModels();
    }, period);
    return () => window.clearInterval(timer);
  }, [engineState, refreshStatusAndModels]);

  const stopOngoingStream = useCallback(async () => {
    abortedByUserRef.current = true;
    const runId = activeRunIdRef.current;
    const chatId = activeStreamChatIdRef.current ?? activeChat?.id;
    if (abortControllerRef.current) {
      abortControllerRef.current.abort();
      abortControllerRef.current = null;
    }
    if (runId || chatId) {
      await stopAgentRun({ run_id: runId, chat_id: chatId });
    }
  }, [activeChat?.id]);

  const handleNewChat = useCallback(async () => {
    if (isStreaming) {
      await stopOngoingStream();
    }
    try {
      const created = await createChat({
        system: draftSettings.system,
        temperature: draftSettings.temperature,
        max_tokens: draftSettings.max_tokens,
        seed: draftSettings.seed,
        model: selectedModel || undefined,
      });
      setActiveChat(created);
      setTimeline([]);
      setBannerError(null);
      await refreshChatsList();
    } catch (err) {
      setBannerError(err instanceof Error ? err.message : 'Could not create chat.');
    }
  }, [draftSettings, isStreaming, refreshChatsList, selectedModel, stopOngoingStream]);

  const handleSelectChat = useCallback(
    async (chatId: string) => {
      if (chatId === activeChat?.id) return;
      if (isStreaming) {
        await stopOngoingStream();
      }
      await loadChatById(chatId);
    },
    [activeChat?.id, isStreaming, loadChatById, stopOngoingStream],
  );

  const handleRenameChat = useCallback(
    async (chatId: string, newTitle: string) => {
      const updated = await patchChat(chatId, { title: newTitle });
      if (activeChat?.id === chatId) {
        setActiveChat(updated);
      }
      await refreshChatsList();
    },
    [activeChat?.id, refreshChatsList],
  );

  const handleDeleteChat = useCallback(
    async (chatId: string) => {
      if (isStreaming && activeChat?.id === chatId) {
        await stopOngoingStream();
      }
      await deleteChat(chatId);
      const remaining = await refreshChatsList();
      if (activeChat?.id === chatId) {
        if (remaining.length > 0) {
          await loadChatById(remaining[0].id);
        } else {
          setActiveChat(null);
          setTimeline([]);
        }
      }
    },
    [activeChat?.id, isStreaming, loadChatById, refreshChatsList, stopOngoingStream],
  );

  const currentSettings: ChatSettings = useMemo(() => {
    if (activeChat) {
      return {
        system: activeChat.system,
        temperature: activeChat.temperature,
        max_tokens: activeChat.max_tokens,
        seed: activeChat.seed,
      };
    }
    return draftSettings;
  }, [activeChat, draftSettings]);

  const hasCustomSettings = useMemo(() => {
    return (
      currentSettings.system.trim() !== DEFAULT_CHAT_SETTINGS.system ||
      currentSettings.temperature !== DEFAULT_CHAT_SETTINGS.temperature ||
      currentSettings.max_tokens !== DEFAULT_CHAT_SETTINGS.max_tokens ||
      currentSettings.seed !== DEFAULT_CHAT_SETTINGS.seed
    );
  }, [currentSettings]);

  const handleSaveSettings = useCallback(
    async (next: ChatSettings) => {
      setSavingSettings(true);
      try {
        if (activeChat) {
          const updated = await patchChat(activeChat.id, next);
          setActiveChat(updated);
        } else {
          setDraftSettings(next);
        }
        setSettingsOpen(false);
        setBannerError(null);
      } catch (err) {
        setBannerError(err instanceof Error ? err.message : 'Could not save settings.');
      } finally {
        setSavingSettings(false);
      }
    },
    [activeChat],
  );

  const handleSelectModel = useCallback(
    async (modelId: string) => {
      setSelectedModel(modelId);
      if (activeChat) {
        try {
          const updated = await patchChat(activeChat.id, { model: modelId });
          setActiveChat(updated);
        } catch (err) {
          setBannerError(err instanceof Error ? err.message : 'Could not update model.');
        }
      }
    },
    [activeChat],
  );

  const handleToggleAgentMode = useCallback(() => {
    if (agentMode) {
      setAgentMode(false);
      return;
    }
    if (!agentIntroSeen) {
      setAgentIntroOpen(true);
      return;
    }
    setAgentMode(true);
  }, [agentIntroSeen, agentMode]);

  const handleConfirmAgentIntro = useCallback(async () => {
    setAgentIntroOpen(false);
    setAgentIntroSeen(true);
    setAgentMode(true);
    await updatePrefs({ agent_intro_seen: true });
  }, []);

  const handleDisableAutoRun = useCallback(async () => {
    if (!activeChat) return;
    setDisablingAutoRun(true);
    try {
      const updated = await patchChat(activeChat.id, { auto_run: false });
      setActiveChat(updated);
      await refreshChatsList();
    } catch (err) {
      setBannerError(err instanceof Error ? err.message : 'Could not turn off auto-run.');
    } finally {
      setDisablingAutoRun(false);
    }
  }, [activeChat, refreshChatsList]);

  const handleExportMarkdown = useCallback(() => {
    if (!activeChat) return;
    const filename = `${slugifyFilename(activeChat.title)}.md`;
    triggerFileDownload(filename, buildMarkdownExport(activeChat), 'text/markdown;charset=utf-8');
  }, [activeChat]);

  const handleExportJson = useCallback(() => {
    if (!activeChat) return;
    const filename = `${slugifyFilename(activeChat.title)}.json`;
    triggerFileDownload(filename, buildJsonExport(activeChat), 'application/json;charset=utf-8');
  }, [activeChat]);

  const handleCopyMarkdown = useCallback(
    async () => (activeChat ? copyToClipboard(buildMarkdownExport(activeChat)) : false),
    [activeChat],
  );

  const handleCopyJson = useCallback(
    async () => (activeChat ? copyToClipboard(buildJsonExport(activeChat)) : false),
    [activeChat],
  );

  const updateToolCardInTimeline = useCallback(
    (toolId: string, updater: (card: ToolCardState) => ToolCardState) => {
      setTimeline((prev) =>
        prev.map((msg) => {
          if (msg.role !== 'assistant' || !msg.parts) return msg;
          let changed = false;
          const nextParts = msg.parts.map((p) => {
            if (p.kind === 'tool' && p.id === toolId) {
              changed = true;
              return { ...p, tool: updater(p.tool) };
            }
            return p;
          });
          return changed ? { ...msg, parts: nextParts } : msg;
        }),
      );
      if (liveTurnRef.current) {
        const cur = liveTurnRef.current;
        const parts = cur.message.parts ?? [];
        const nextParts = parts.map((p) =>
          p.kind === 'tool' && p.id === toolId ? { ...p, tool: updater(p.tool) } : p,
        );
        liveTurnRef.current = {
          ...cur,
          message: { ...cur.message, parts: nextParts },
        };
      }
    },
    [],
  );

  const handleToolDecision = useCallback(
    async (toolId: string, decision: ToolDecision) => {
      updateToolCardInTimeline(toolId, markToolDecisionPending);
      try {
        const res = await submitAgentDecision(toolId, decision);
        updateToolCardInTimeline(toolId, (card) => applyToolDecisionAccepted(card, decision));
        if (decision === 'auto') {
          setActiveChat((prev) => (prev ? { ...prev, auto_run: true } : prev));
          const targetChatId = res.chat_id ?? activeStreamChatIdRef.current ?? activeChat?.id;
          if (targetChatId) {
            setChats((prev) =>
              prev.map((c) => (c.id === targetChatId ? { ...c, auto_run: true } : c)),
            );
          }
        }
      } catch (err) {
        const status = err instanceof ApiError ? err.status : undefined;
        const msg =
          status === 404
            ? 'This approval request expired or is no longer active.'
            : err instanceof Error
              ? err.message
              : 'Could not send decision.';
        updateToolCardInTimeline(toolId, (card) => applyToolDecisionFailed(card, msg, status));
      }
    },
    [activeChat?.id, updateToolCardInTimeline],
  );

  const runStreamTurn = useCallback(
    async (opts: {
      prompt?: string;
      regenerate?: boolean;
      editIndex?: number;
      baseTimeline: UiMessage[];
    }) => {
      if (isStreaming) return;
      setBannerError(null);

      const liveId = `live-${Date.now()}`;
      const initialLive = createLiveTurnState(liveId, Date.now());
      liveTurnRef.current = initialLive;
      abortedByUserRef.current = false;
      activeRunIdRef.current = undefined;
      activeStreamChatIdRef.current = activeChat?.id;

      const controller = new AbortController();
      abortControllerRef.current = controller;
      setIsStreaming(true);

      const nextBase: UiMessage[] = [...opts.baseTimeline];
      if (!opts.regenerate && opts.prompt) {
        nextBase.push({
          id: `user-${Date.now()}`,
          role: 'user',
          createdAt: new Date(),
          serverIndex: opts.editIndex ?? activeChat?.messages.length ?? 0,
          userText: opts.prompt,
        });
      }
      setTimeline([...nextBase, initialLive.message]);

      const settings = currentSettings;
      const payload: StreamChatRequest = {
        agent: agentMode,
        system: settings.system,
        temperature: settings.temperature,
        max_tokens: settings.max_tokens,
        seed: settings.seed,
      };
      if (activeChat?.id) payload.chat_id = activeChat.id;
      if (selectedModel) payload.model = selectedModel;
      if (opts.regenerate) {
        payload.regenerate = true;
      } else {
        payload.prompt = opts.prompt;
        if (opts.editIndex !== undefined) {
          payload.edit_index = opts.editIndex;
        }
      }

      const syncLiveMessage = (nextTurn: LiveTurnState) => {
        liveTurnRef.current = nextTurn;
        if (nextTurn.chatId) {
          activeStreamChatIdRef.current = nextTurn.chatId;
        }
        if (nextTurn.runId) {
          activeRunIdRef.current = nextTurn.runId;
        }
        if (nextTurn.autoRun) {
          setActiveChat((prev) =>
            prev && (!nextTurn.chatId || prev.id === nextTurn.chatId)
              ? { ...prev, auto_run: true }
              : prev,
          );
        }
        if (nextTurn.chatTitle && nextTurn.chatId) {
          setActiveChat((prev) =>
            prev && prev.id === nextTurn.chatId ? { ...prev, title: nextTurn.chatTitle! } : prev,
          );
        }
        setTimeline([...nextBase, nextTurn.message]);
      };

      try {
        await streamChatTurn(payload, controller.signal, {
          onHeaders: ({ chatId, runId }) => {
            if (chatId) activeStreamChatIdRef.current = chatId;
            if (runId) activeRunIdRef.current = runId;
          },
          onEvent: (ev) => {
            const cur = liveTurnRef.current;
            if (!cur) return;
            const next = reduceLiveTurn(cur, ev, Date.now());
            syncLiveMessage(next);
          },
        });
        setEngineOnline(true);
      } catch (err) {
        const isAbort =
          abortedByUserRef.current ||
          (err instanceof DOMException && err.name === 'AbortError') ||
          (err instanceof Error && err.name === 'AbortError');
        const cur = liveTurnRef.current;
        if (isAbort && cur) {
          syncLiveMessage({
            ...cur,
            done: true,
            doneReason: 'aborted',
            message: {
              ...cur.message,
              truncated: true,
              isStreaming: false,
            },
          });
        } else {
          const errMsg = err instanceof Error ? err.message : 'Stream failed';
          if (cur) {
            syncLiveMessage({
              ...cur,
              done: true,
              doneReason: 'error',
              message: {
                ...cur.message,
                isStreaming: false,
                errorText: errMsg,
              },
            });
          } else {
            setBannerError(errMsg);
          }
        }
      } finally {
        abortControllerRef.current = null;
        setIsStreaming(false);

        const settledTurn = liveTurnRef.current;
        if (settledTurn && settledTurn.message.isStreaming) {
          syncLiveMessage({
            ...settledTurn,
            done: true,
            message: { ...settledTurn.message, isStreaming: false },
          });
        }

        const resolvedChatId = activeStreamChatIdRef.current ?? activeChat?.id;
        if (resolvedChatId) {
          if (abortedByUserRef.current) {
            // Give the proxy a brief window to flush the truncated partial reply on disconnect.
            await new Promise((r) => window.setTimeout(r, 250));
          }
          try {
            const refreshed = await getChat(resolvedChatId);
            setActiveChat(refreshed);
            const refreshedTimeline = buildTimelineFromServerMessages(
              refreshed.id,
              refreshed.messages,
            );
            // Keep any live notices or errors visible if server does not persist notice events.
            const liveNotices = (liveTurnRef.current?.message.parts ?? []).filter(
              (p) => p.kind === 'notice',
            );
            if (
              liveNotices.length > 0 &&
              refreshedTimeline.length > 0 &&
              refreshedTimeline[refreshedTimeline.length - 1].role === 'assistant'
            ) {
              const last = refreshedTimeline[refreshedTimeline.length - 1];
              const existingNoticeTexts = new Set(
                (last.parts ?? [])
                  .filter((p) => p.kind === 'notice')
                  .map((p) => (p.kind === 'notice' ? p.text : '')),
              );
              const missing = liveNotices.filter(
                (p) => p.kind === 'notice' && !existingNoticeTexts.has(p.text),
              );
              if (missing.length > 0) {
                refreshedTimeline[refreshedTimeline.length - 1] = {
                  ...last,
                  parts: [...missing, ...(last.parts ?? [])],
                };
              }
            }
            // If aborted and server hasn't persisted the assistant turn yet, keep local truncated view.
            const lastRefreshed = refreshedTimeline[refreshedTimeline.length - 1];
            if (
              abortedByUserRef.current &&
              liveTurnRef.current &&
              (!lastRefreshed || lastRefreshed.role !== 'assistant')
            ) {
              setTimeline([...refreshedTimeline, liveTurnRef.current.message]);
            } else {
              setTimeline(refreshedTimeline);
            }
          } catch {
            // Keep live rendered timeline if refresh fails.
          }
          await refreshChatsList();
        }
        liveTurnRef.current = null;
        activeRunIdRef.current = undefined;
      }
    },
    [activeChat, agentMode, currentSettings, isStreaming, refreshChatsList, selectedModel],
  );

  const handleOnNew = useCallback(
    async (message: AppendMessage) => {
      const text = extractAppendText(message);
      if (!text) return;
      await runStreamTurn({
        prompt: text,
        baseTimeline: timeline,
      });
    },
    [runStreamTurn, timeline],
  );

  const handleOnEdit = useCallback(
    async (message: AppendMessage) => {
      const text = extractAppendText(message);
      if (!text) return;
      let targetIdx = 0;
      let serverIndex = 0;
      if (message.parentId === null) {
        targetIdx = 0;
        serverIndex = timeline[0]?.serverIndex ?? 0;
      } else {
        const parentPos = timeline.findIndex((m) => m.id === message.parentId);
        if (parentPos >= 0) {
          targetIdx = parentPos + 1;
          serverIndex = timeline[targetIdx]?.serverIndex ?? activeChat?.messages.length ?? 0;
        }
      }
      await runStreamTurn({
        prompt: text,
        editIndex: serverIndex,
        baseTimeline: timeline.slice(0, targetIdx),
      });
    },
    [activeChat?.messages.length, runStreamTurn, timeline],
  );

  const handleOnReload = useCallback(async () => {
    if (!activeChat?.id) return;
    let trimPos = timeline.length;
    while (trimPos > 0 && timeline[trimPos - 1].role === 'assistant') {
      trimPos -= 1;
    }
    await runStreamTurn({
      regenerate: true,
      baseTimeline: timeline.slice(0, trimPos),
    });
  }, [activeChat?.id, runStreamTurn, timeline]);

  const handleOnCancel = useCallback(async () => {
    await stopOngoingStream();
  }, [stopOngoingStream]);

  const runtime = useExternalStoreRuntime<UiMessage>({
    messages: timeline,
    isRunning: isStreaming,
    convertMessage: convertUiMessage,
    onNew: handleOnNew,
    onEdit: handleOnEdit,
    onReload: handleOnReload,
    onCancel: handleOnCancel,
  });

  const threadCallbacksValue = useMemo(() => {
    const toolsById = new Map<string, ToolCardState>();
    const uiMessagesById = new Map<string, UiMessage>();
    for (const msg of timeline) {
      uiMessagesById.set(msg.id, msg);
      if (msg.parts) {
        for (const p of msg.parts) {
          if (p.kind === 'tool') {
            toolsById.set(p.id, p.tool);
          }
        }
      }
    }
    return {
      toolsById,
      uiMessagesById,
      onToolDecision: handleToolDecision,
    };
  }, [handleToolDecision, timeline]);

  return (
    <AssistantRuntimeProvider runtime={runtime}>
      <ThreadCallbacksContext.Provider value={threadCallbacksValue}>
        <div className="app-shell">
          <Sidebar
            open={sidebarOpen}
            isNarrow={isNarrow}
            chats={chats}
            activeChatId={activeChat?.id ?? null}
            disabled={isStreaming}
            onClose={() => setSidebarOpen(false)}
            onNewChat={() => void handleNewChat()}
            onSelectChat={(id) => void handleSelectChat(id)}
            onRenameChat={handleRenameChat}
            onDeleteChat={handleDeleteChat}
          />

          <main className="main-stage">
            <HeaderBar
              chatTitle={activeChat?.title ?? 'New chat'}
              hasActiveChat={Boolean(activeChat)}
              hasCustomSettings={hasCustomSettings}
              isStreaming={isStreaming}
              modelsData={modelsData}
              engineModel={engineModel}
              engineState={engineState}
              selectedModel={selectedModel}
              onToggleSidebar={handleToggleSidebar}
              onSelectModel={(id) => void handleSelectModel(id)}
              onOpenSettings={() => setSettingsOpen(true)}
              onExportMarkdown={handleExportMarkdown}
              onExportJson={handleExportJson}
              onCopyMarkdown={handleCopyMarkdown}
              onCopyJson={handleCopyJson}
            />

            <AutoRunBanner
              visible={Boolean(activeChat?.auto_run)}
              busy={disablingAutoRun}
              onDisable={() => void handleDisableAutoRun()}
            />

            <ChatThread
              agentMode={agentMode}
              isStreaming={isStreaming}
              engineOnline={engineOnline}
              bannerError={bannerError}
              onDismissError={() => setBannerError(null)}
              onToggleAgentMode={handleToggleAgentMode}
            />
          </main>

          <SettingsDialog
            open={settingsOpen}
            settings={currentSettings}
            contextLength={modelsData?.context_length ?? null}
            saving={savingSettings}
            onClose={() => setSettingsOpen(false)}
            onSave={handleSaveSettings}
          />

          <AgentIntroDialog
            open={agentIntroOpen}
            onCancel={() => setAgentIntroOpen(false)}
            onConfirm={() => void handleConfirmAgentIntro()}
          />
        </div>
      </ThreadCallbacksContext.Provider>
    </AssistantRuntimeProvider>
  );
};
