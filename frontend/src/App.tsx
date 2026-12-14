import {
  useEffect,
  useRef,
  useState,
  type FormEvent,
  type UIEvent,
} from 'react'
import './App.css'
import {
  boundedErrorText,
  ChatStreamError,
  requestChatConfig,
  requestChat,
  requestCancel,
  type ChatNonce,
  type ChatCitation,
  type ChatCancelStatus,
  type ChatUsage,
} from './chat/chatStream'
import { MarkdownContent } from './chat/MarkdownContent'
import { KnowledgeWorkspace } from './knowledge/KnowledgeWorkspace'
import {
  ApiError,
  requestChatStatus,
  requestConversations,
  requestCreateConversation,
  requestDeleteConversation,
  requestLogin,
  requestLogout,
  requestMe,
  requestKnowledgeBases,
  requestRenameConversation,
  requestTurns,
  type ConversationSummary,
  type KnowledgeBase,
  type RuntimeStatus,
  type TurnCitation,
  type TurnRecord,
} from './api'

type ChatStatus =
  | 'idle'
  | 'streaming'
  | 'stopping'
  | 'complete'
  | 'failed'
  | 'cancelled'
  | 'rejected'
  | 'unknown'

type MessageState =
  | 'streaming'
  | 'stopping'
  | 'complete'
  | 'failed'
  | 'cancelled'
  | 'unknown'

type CancelOutcome = ChatCancelStatus | 'UNKNOWN'

type CancelOutcomeState = {
  runId: string
  outcome: CancelOutcome
}

type DisplayMessage = {
  id: string
  role: 'user' | 'assistant'
  text: string
  state?: MessageState
  usage?: ChatUsage
  citations?: Array<ChatCitation | TurnCitation>
}

type AuthState = 'checking' | 'anonymous' | 'authenticated'

type AppProps = {
  streamTimeoutMs?: number
}

const STATUS_LABELS: Record<ChatStatus, string> = {
  idle: 'Ready',
  streaming: 'Streaming',
  stopping: 'Stopping',
  complete: 'Complete',
  failed: 'Failed',
  cancelled: 'Cancelled',
  rejected: 'Rejected',
  unknown: 'Unknown',
}

const AUTO_SCROLL_THRESHOLD = 48

function isConversationNearBottom(viewport: HTMLDivElement): boolean {
  return (
    viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight <
    AUTO_SCROLL_THRESHOLD
  )
}

function formatUsd(value: string | null | undefined): string {
  if (value === null || value === undefined) {
    return 'N/A'
  }
  const amount = Number(value)
  return Number.isFinite(amount) ? `$${amount.toFixed(6)}` : 'N/A'
}

function formatTime(value: string | null | undefined): string {
  if (!value) {
    return 'N/A'
  }
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? 'N/A' : date.toLocaleString()
}

function createUuid(): string {
  if (typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, (value) => value.toString(16).padStart(2, '0'))
  return [
    hex.slice(0, 4).join(''),
    hex.slice(4, 6).join(''),
    hex.slice(6, 8).join(''),
    hex.slice(8, 10).join(''),
    hex.slice(10).join(''),
  ].join('-')
}

function messagesFromTurns(turns: TurnRecord[]): DisplayMessage[] {
  return turns.flatMap((turn) => [
    {
      id: `turn-${turn.sequence}-user`,
      role: 'user' as const,
      text: turn.userMessage,
      state: 'complete' as const,
    },
    {
      id: `turn-${turn.sequence}-assistant`,
      role: 'assistant' as const,
      text: turn.assistantMessage,
      state: 'complete' as const,
      citations: turn.citations,
    },
  ])
}

function App({ streamTimeoutMs = 15_000 }: AppProps) {
  const [auth, setAuth] = useState<AuthState>('checking')
  const [accountGeneration, setAccountGeneration] = useState(0)
  const [view, setView] = useState<'chat' | 'knowledge'>('chat')
  const [username, setUsername] = useState('')
  const [loginUsername, setLoginUsername] = useState('')
  const [loginPassword, setLoginPassword] = useState('')
  const [loginError, setLoginError] = useState('')
  const [loggingIn, setLoggingIn] = useState(false)
  const [loggingOut, setLoggingOut] = useState(false)
  const [runtime, setRuntime] = useState<ChatNonce | null>(null)
  const [runtimeState, setRuntimeState] = useState<
    'loading' | 'ready' | 'error'
  >('loading')
  const [modelStatus, setModelStatus] = useState<RuntimeStatus | null>(null)
  const [modelStatusState, setModelStatusState] = useState<
    'checking' | 'current' | 'stale'
  >('checking')
  const [renaming, setRenaming] = useState(false)
  const [renameValue, setRenameValue] = useState('')
  const [conversations, setConversations] = useState<ConversationSummary[]>([])
  const [creatingConversation, setCreatingConversation] = useState(false)
  const [knowledgeBases, setKnowledgeBases] = useState<KnowledgeBase[]>([])
  const [newPurpose, setNewPurpose] = useState<'CHAT' | 'RAG'>('CHAT')
  const [newKnowledgeBaseId, setNewKnowledgeBaseId] = useState('')
  const [activeConversationId, setActiveConversationId] = useState<string | null>(null)
  const [loadingHistory, setLoadingHistory] = useState(false)
  const [message, setMessage] = useState('')
  const [messages, setMessages] = useState<DisplayMessage[]>([])
  const [status, setStatus] = useState<ChatStatus>('idle')
  const [error, setError] = useState('')
  const activeRunRef = useRef<string | null>(null)
  const submitInFlightRef = useRef(false)
  const logoutControllerRef = useRef<AbortController | null>(null)
  const cancelRequestedRunRef = useRef<string | null>(null)
  const cancelOutcomeRef = useRef<CancelOutcomeState | null>(null)
  const controllerRef = useRef<AbortController | null>(null)
  const accountControllerRef = useRef<AbortController | null>(null)
  const createConversationControllerRef = useRef<AbortController | null>(null)
  const timeoutRef = useRef<number | null>(null)
  const activeConversationRef = useRef<string | null>(null)
  const conversationViewportRef = useRef<HTMLDivElement | null>(null)
  const autoScrollRef = useRef(true)
  const historyRequestRef = useRef(0)
  const runtimeRequestRef = useRef(0)
  const modelStatusRequestRef = useRef(0)
  const knowledgeBasesRequestRef = useRef(0)
  const authGenerationRef = useRef(0)
  const mountedRef = useRef(true)
  const isBusy = status === 'streaming' || status === 'stopping'
  const messageLength = Array.from(message).length
  const mode = runtime?.mode ?? null
  const modeLabel =
    mode === 'FAKE'
      ? 'Fake'
      : mode === 'STUB'
        ? 'Stub'
        : mode === 'LIVE'
          ? 'Live'
          : 'Mode unavailable'
  const activeConversation =
    conversations.find((item) => item.id === activeConversationId) ?? null
  const selectedPurpose = activeConversation
    ? activeConversation.purpose === 'RAG'
      ? 'RAG'
      : 'CHAT'
    : newPurpose
  const maxInputCodePoints =
    selectedPurpose === 'RAG'
      ? (runtime?.ragMaxQueryCodePoints ?? 2000)
      : (runtime?.maxInputCodePoints ?? 8000)
  const selectedKnowledgeBaseId = activeConversation
    ? activeConversation.purpose === 'RAG'
      ? (activeConversation.knowledgeBaseId ?? '')
      : ''
    : newKnowledgeBaseId
  const liveReady =
    runtimeState === 'ready' &&
    mode !== null &&
    (mode !== 'LIVE' ||
      (modelStatusState === 'current' &&
        modelStatus?.authorizationState === 'ACTIVE'))

  function isCurrentAccount(generation: number) {
    return mountedRef.current && authGenerationRef.current === generation
  }

  function beginAccountSession() {
    authGenerationRef.current++
    setAccountGeneration(authGenerationRef.current)
    accountControllerRef.current?.abort()
    const controller = new AbortController()
    accountControllerRef.current = controller
    return controller.signal
  }

  function invalidateAccountSession() {
    authGenerationRef.current++
    setAccountGeneration(authGenerationRef.current)
    accountControllerRef.current?.abort()
    accountControllerRef.current = null
    controllerRef.current?.abort()
    controllerRef.current = null
    logoutControllerRef.current?.abort()
    logoutControllerRef.current = null
    createConversationControllerRef.current?.abort()
    createConversationControllerRef.current = null
    historyRequestRef.current++
    modelStatusRequestRef.current++
    knowledgeBasesRequestRef.current++
    activeRunRef.current = null
    submitInFlightRef.current = false
    clearKnowledgeBases()
    setAuth('anonymous')
    setUsername('')
    setLoginUsername('')
    setLoginPassword('')
    setConversations([])
    setActiveConversationId(null)
    activeConversationRef.current = null
    setMessages([])
    setModelStatus(null)
    setModelStatusState('stale')
    setCreatingConversation(false)
    setLoggingOut(false)
    setLoadingHistory(false)
    setMessage('')
    setRenaming(false)
    setRenameValue('')
    setNewPurpose('CHAT')
    setStatus('idle')
    setError('')
  }

  useEffect(() => {
    const controller = new AbortController()
    void loadRuntime(controller.signal)
    return () => controller.abort()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  async function loadRuntime(signal = new AbortController().signal) {
    const requestId = runtimeRequestRef.current + 1
    runtimeRequestRef.current = requestId
    setRuntimeState('loading')
    try {
      const config = await requestChatConfig(signal)
      if (!mountedRef.current || runtimeRequestRef.current !== requestId) {
        return
      }
      setRuntime(config)
      setRuntimeState('ready')
    } catch (caught) {
      if (
        !mountedRef.current ||
        runtimeRequestRef.current !== requestId ||
        (caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        return
      }
      setRuntime(null)
      setRuntimeState('error')
    }
  }

  useEffect(() => {
    const controller = new AbortController()
    requestMe(controller.signal)
      .then((me) => {
        if (me === null) {
          invalidateAccountSession()
          return
        }
        const signal = beginAccountSession()
        setUsername(me.username)
        setAuth('authenticated')
        void bootstrap(me.username, signal)
      })
      .catch((caught) => {
        if (!(caught instanceof DOMException && caught.name === 'AbortError')) {
          invalidateAccountSession()
        }
      })
    return () => controller.abort()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      runtimeRequestRef.current++
      modelStatusRequestRef.current++
      knowledgeBasesRequestRef.current++
      controllerRef.current?.abort()
      accountControllerRef.current?.abort()
      logoutControllerRef.current?.abort()
      createConversationControllerRef.current?.abort()
      if (timeoutRef.current !== null) {
        window.clearTimeout(timeoutRef.current)
      }
    }
  }, [])

  useEffect(() => {
    if (!autoScrollRef.current) {
      return
    }
    const viewport = conversationViewportRef.current
    if (viewport !== null) {
      viewport.scrollTop = viewport.scrollHeight
    }
  }, [messages, loadingHistory])

  function handleConversationScroll(event: UIEvent<HTMLDivElement>) {
    autoScrollRef.current = isConversationNearBottom(event.currentTarget)
  }

  useEffect(() => {
    if (auth !== 'authenticated') {
      return
    }
    const refresh = () => {
      void loadRuntime()
      void refreshModelStatus()
      void refreshKnowledgeBases()
    }
    window.addEventListener('focus', refresh)
    return () => window.removeEventListener('focus', refresh)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [auth])

  async function bootstrap(name: string, signal: AbortSignal) {
    const generation = authGenerationRef.current
    try {
      const list = await requestConversations(signal)
      if (!isCurrentAccount(generation) || signal.aborted) {
        return
      }
      setConversations(list)
      void refreshKnowledgeBases(signal, generation)
      await refreshModelStatus(signal, generation)
      if (!isCurrentAccount(generation) || signal.aborted) {
        return
      }
      if (list.length > 0) {
        await selectConversation(list[0].id, signal, generation)
      } else {
        activeConversationRef.current = null
        setActiveConversationId(null)
        setMessages([])
        setStatus('idle')
      }
      if (isCurrentAccount(generation) && !signal.aborted) {
        setUsername(name)
      }
    } catch (caught) {
      if (
        isCurrentAccount(generation) &&
        !signal.aborted &&
        !(caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        handleAuthFailure(caught)
      }
    }
  }

  async function refreshKnowledgeBases(
    signal = accountControllerRef.current?.signal ?? new AbortController().signal,
    generation = authGenerationRef.current,
  ) {
    const requestId = knowledgeBasesRequestRef.current + 1
    knowledgeBasesRequestRef.current = requestId
    try {
      const bases = await requestKnowledgeBases(signal)
      if (
        !isCurrentAccount(generation) ||
        knowledgeBasesRequestRef.current !== requestId
      ) {
        return
      }
      setKnowledgeBases(bases)
      setNewKnowledgeBaseId((current) =>
        current !== '' && bases.some((base) => base.id === current)
          ? current
          : (bases[0]?.id ?? ''),
      )
    } catch (caught) {
      if (
        isCurrentAccount(generation) &&
        knowledgeBasesRequestRef.current === requestId &&
        !(caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        handleAuthFailure(caught)
      }
    }
  }

  function clearKnowledgeBases() {
    knowledgeBasesRequestRef.current++
    setKnowledgeBases([])
    setNewKnowledgeBaseId('')
  }

  async function refreshConversations() {
    const generation = authGenerationRef.current
    const signal =
      accountControllerRef.current?.signal ?? new AbortController().signal
    try {
      const list = await requestConversations(signal)
      if (isCurrentAccount(generation) && !signal.aborted) {
        setConversations(list)
      }
    } catch (caught) {
      if (
        isCurrentAccount(generation) &&
        !(caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        handleAuthFailure(caught)
      }
    }
  }

  async function refreshModelStatus(
    signal = accountControllerRef.current?.signal ?? new AbortController().signal,
    generation = authGenerationRef.current,
  ) {
    const requestId = modelStatusRequestRef.current + 1
    modelStatusRequestRef.current = requestId
    setModelStatusState('checking')
    try {
      const next = await requestChatStatus(signal)
      if (
        !isCurrentAccount(generation) ||
        modelStatusRequestRef.current !== requestId
      ) {
        return
      }
      setModelStatus(next)
      setModelStatusState('current')
    } catch (caught) {
      if (
        !isCurrentAccount(generation) ||
        modelStatusRequestRef.current !== requestId ||
        (caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        return
      }
      if (handleAuthFailure(caught)) {
        return
      }
      setModelStatus(null)
      setModelStatusState('stale')
    }
  }

  function handleAuthFailure(caught: unknown) {
    if (caught instanceof ApiError && caught.status === 401) {
      invalidateAccountSession()
      return true
    }
    return false
  }

  function handleKnowledgeUnauthorized(generation: number) {
    if (authGenerationRef.current === generation) {
      invalidateAccountSession()
    }
  }

  async function selectConversation(
    id: string,
    signal = accountControllerRef.current?.signal ??
      new AbortController().signal,
    generation = authGenerationRef.current,
  ) {
    if (isBusy) {
      return
    }
    if (!isCurrentAccount(generation)) {
      return
    }
    const requestId = historyRequestRef.current + 1
    historyRequestRef.current = requestId
    setActiveConversationId(id)
    activeConversationRef.current = id
    autoScrollRef.current = true
    setLoadingHistory(true)
    setError('')
    setStatus('idle')
    try {
      const turns = await requestTurns(id, signal)
      if (
        isCurrentAccount(generation) &&
        historyRequestRef.current === requestId
      ) {
        setMessages(messagesFromTurns(turns))
      }
    } catch (caught) {
      if (!isCurrentAccount(generation)) {
        return
      }
      if (handleAuthFailure(caught)) {
        return
      }
      if (caught instanceof ApiError && caught.status === 404) {
        setMessages([])
        await refreshConversations()
      } else if (!(caught instanceof DOMException && caught.name === 'AbortError')) {
        setError('The conversation history could not be loaded.')
      }
    } finally {
      if (
        isCurrentAccount(generation) &&
        historyRequestRef.current === requestId
      ) {
        setLoadingHistory(false)
      }
    }
  }

  async function login(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (loggingIn || loginUsername.trim() === '' || loginPassword === '') {
      return
    }
    setLoggingIn(true)
    setLoginError('')
    const controller = new AbortController()
    try {
      const me = await requestLogin(loginUsername.trim(), loginPassword, controller.signal)
      const signal = beginAccountSession()
      clearKnowledgeBases()
      setLoginPassword('')
      setAuth('authenticated')
      setUsername(me.username)
      await bootstrap(me.username, signal)
    } catch (caught) {
      if (caught instanceof ApiError) {
        setLoginError(
          caught.code === 'login_locked'
            ? 'Too many failed attempts. Try again later.'
            : 'The username or password is invalid.',
        )
      } else {
        setLoginError('The login request could not be completed.')
      }
    } finally {
      setLoggingIn(false)
    }
  }

  async function logout() {
    if (logoutControllerRef.current !== null) {
      return
    }
    const controller = new AbortController()
    logoutControllerRef.current = controller
    setLoggingOut(true)
    const generation = authGenerationRef.current
    try {
      await requestLogout(controller.signal)
    } catch {
      // The local session is treated as closed even if the response is lost.
    }
    if (authGenerationRef.current === generation) {
      invalidateAccountSession()
    }
    if (logoutControllerRef.current === controller) {
      logoutControllerRef.current = null
      setLoggingOut(false)
    }
  }

  function updateMessage(value: string) {
    if (Array.from(value).length <= maxInputCodePoints) {
      setMessage(value)
    }
  }

  function updateAssistant(runId: string, update: Partial<DisplayMessage>) {
    if (activeRunRef.current !== runId) {
      return
    }
    setMessages((current) =>
      current.map((item) =>
        item.id === `${runId}-assistant` ? { ...item, ...update } : item,
      ),
    )
  }

  function removePendingRun(runId: string) {
    setMessages((current) =>
      current.filter(
        (item) =>
          item.id !== `${runId}-user` &&
          item.id !== `${runId}-assistant`,
      ),
    )
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const submittedMessage = message.trim()
    if (
      submittedMessage.length === 0 ||
      submitInFlightRef.current ||
      creatingConversation ||
      isBusy ||
      activeRunRef.current !== null ||
      runtimeState !== 'ready' ||
      mode === null ||
      messageLength > maxInputCodePoints ||
      !liveReady
    ) {
      return
    }
    submitInFlightRef.current = true
    const authGeneration = authGenerationRef.current
    try {
      const confirmedMode = mode
      let conversationId = activeConversationRef.current
      if (conversationId === null) {
        const createController = new AbortController()
        createConversationControllerRef.current = createController
        setCreatingConversation(true)
        try {
          const created = await requestCreateConversation(
            createController.signal,
            newPurpose,
            newPurpose === 'RAG' ? newKnowledgeBaseId : null,
          )
          if (
            !mountedRef.current ||
            authGenerationRef.current !== authGeneration
          ) {
            return
          }
          conversationId = created.id
          activeConversationRef.current = created.id
          setActiveConversationId(created.id)
          setConversations((current) => [created, ...current])
        } catch (caught) {
          if (
            authGenerationRef.current === authGeneration &&
            !(caught instanceof DOMException && caught.name === 'AbortError')
          ) {
            if (handleAuthFailure(caught)) {
              return
            }
            setError('A new conversation could not be created.')
          }
          return
        } finally {
          if (createConversationControllerRef.current === createController) {
            createConversationControllerRef.current = null
            setCreatingConversation(false)
          }
        }
      }

    const runId = createUuid()
    const controller = new AbortController()
    activeRunRef.current = runId
    cancelRequestedRunRef.current = null
    cancelOutcomeRef.current = null
    controllerRef.current = controller
    let accepted = false
    let postStarted = false

    autoScrollRef.current = true
    setMessage('')
    setError('')
    setStatus('streaming')
    setMessages((current) => [
      ...current,
      {
        id: `${runId}-user`,
        role: 'user',
        text: submittedMessage,
      },
      {
        id: `${runId}-assistant`,
        role: 'assistant',
        text: '',
        state: 'streaming',
      },
    ])
    timeoutRef.current = window.setTimeout(
      () => controller.abort(),
      runtime?.streamTimeoutMs ?? streamTimeoutMs,
    )

    try {
      await requestChat(
        {
          conversationId,
          runId,
          newConversation: false,
          message: submittedMessage,
          confirmedMode,
          externalProviderConfirmed: confirmedMode === 'LIVE',
          purpose: selectedPurpose,
          ...(selectedPurpose === 'RAG' && selectedKnowledgeBaseId
            ? { knowledgeBaseId: selectedKnowledgeBaseId }
            : {}),
        },
        controller.signal,
        {
          onPostStarted: () => {
            postStarted = true
          },
          onAccepted: () => {
            accepted = true
          },
          onChunk: (chunk) => {
            if (activeRunRef.current !== runId) {
              return
            }
            const cancelOutcome = cancelOutcomeRef.current
            if (
              cancelOutcome?.runId === runId &&
              cancelOutcome.outcome !== 'SUCCEEDED'
            ) {
              return
            }
            setMessages((current) =>
              current.map((item) =>
                item.id === `${runId}-assistant`
                  ? { ...item, text: item.text + chunk }
                  : item,
              ),
            )
          },
          onDone: (usage, citations) => {
            const cancelOutcome = cancelOutcomeRef.current
            if (
              cancelOutcome?.runId === runId &&
              cancelOutcome.outcome !== 'SUCCEEDED'
            ) {
              return
            }
            updateAssistant(runId, { state: 'complete', usage, citations })
            if (activeRunRef.current === runId) {
              setStatus('complete')
            }
            void refreshConversations()
            void refreshModelStatus()
          },
          onCancelled: () => {
            updateAssistant(runId, { state: 'cancelled' })
            if (activeRunRef.current === runId) {
              setStatus('cancelled')
            }
            void refreshConversations()
            void refreshModelStatus()
          },
        },
      )
    } catch (caught) {
      if (
        authGenerationRef.current !== authGeneration ||
        activeRunRef.current !== runId
      ) {
        return
      }
      if (caught instanceof ChatStreamError && caught.code === 'unauthorized') {
        invalidateAccountSession()
        return
      }
      if (caught instanceof ApiError && caught.status === 401) {
        handleAuthFailure(caught)
        return
      }
      const cancelOutcome =
        cancelOutcomeRef.current as CancelOutcomeState | null
      if (cancelOutcome?.runId === runId) {
        if (cancelOutcome.outcome === 'CANCELLED') {
          setStatus('cancelled')
          updateAssistant(runId, { state: 'cancelled' })
        } else if (cancelOutcome.outcome === 'FAILED') {
          setStatus('failed')
          updateAssistant(runId, { state: 'failed' })
        } else if (cancelOutcome.outcome === 'SUCCEEDED') {
          setStatus('unknown')
          setError(
            'The server completed this response, but the full output was not received.',
          )
          updateAssistant(runId, { state: 'unknown' })
        } else {
          setStatus('unknown')
          updateAssistant(runId, { state: 'unknown' })
        }
        return
      }
      if (caught instanceof DOMException && caught.name === 'AbortError') {
        const kind = accepted || postStarted ? 'unknown' : 'rejected'
        setError(
          boundedErrorText(
            kind === 'unknown'
              ? 'The request timed out after it was sent; its result is unknown.'
              : 'The request timed out before the server accepted it.',
          ),
        )
        setStatus(kind)
        if (kind === 'unknown') {
          updateAssistant(runId, { state: 'unknown' })
        } else {
          removePendingRun(runId)
        }
      } else if (caught instanceof ChatStreamError) {
        setError(boundedErrorText(caught.message))
        setStatus(caught.kind)
        if (caught.code === 'mode_changed') {
          void loadRuntime()
        }
        if (caught.kind === 'rejected') {
          removePendingRun(runId)
        } else {
          updateAssistant(runId, {
            state: caught.kind === 'failed' ? 'failed' : 'unknown',
          })
        }
      } else {
        const kind = accepted || postStarted ? 'unknown' : 'rejected'
        setError(
          boundedErrorText(
            kind === 'unknown'
              ? 'The request result is unknown. Reload the conversation before sending again.'
              : 'The local request could not be sent.',
          ),
        )
        setStatus(kind)
        if (kind === 'unknown') {
          updateAssistant(runId, { state: 'unknown' })
        } else {
          removePendingRun(runId)
        }
      }
    } finally {
      if (accepted || postStarted) {
        void refreshModelStatus()
      }
      if (activeRunRef.current === runId) {
        activeRunRef.current = null
      }
      if (cancelRequestedRunRef.current === runId) {
        cancelRequestedRunRef.current = null
      }
      const finalCancelOutcome =
        cancelOutcomeRef.current as CancelOutcomeState | null
      if (finalCancelOutcome?.runId === runId) {
        cancelOutcomeRef.current = null
      }
      if (controllerRef.current === controller) {
        controllerRef.current = null
      }
      if (timeoutRef.current !== null) {
        window.clearTimeout(timeoutRef.current)
        timeoutRef.current = null
      }
    }
    } finally {
      submitInFlightRef.current = false
    }
  }

  async function stop() {
    const runId = activeRunRef.current
    const controller = controllerRef.current
    const conversationId = activeConversationRef.current
    if (
      runId === null ||
      controller === null ||
      conversationId === null ||
      status !== 'streaming' ||
      cancelRequestedRunRef.current === runId
    ) {
      return
    }
    const authGeneration = authGenerationRef.current
    cancelRequestedRunRef.current = runId
    setError('')
    setStatus('stopping')
    updateAssistant(runId, { state: 'stopping' })
    try {
      const canceled = await requestCancel(
        { conversationId, runId },
        controller.signal,
      )
      if (activeRunRef.current !== runId) {
        return
      }
      cancelOutcomeRef.current = { runId, outcome: canceled.status }
      if (canceled.status === 'CANCELLED') {
        setStatus('cancelled')
        updateAssistant(runId, { state: 'cancelled' })
      } else if (canceled.status === 'FAILED') {
        setStatus('failed')
        setError('The Chat response failed before completion.')
        updateAssistant(runId, { state: 'failed' })
      } else {
        setError('Completion won the Stop race; waiting for the final output.')
      }
    } catch (caught) {
      if (
        authGenerationRef.current !== authGeneration ||
        activeRunRef.current !== runId
      ) {
        return
      }
      if (caught instanceof ChatStreamError && caught.code === 'unauthorized') {
        invalidateAccountSession()
        return
      }
      if (handleAuthFailure(caught)) {
        return
      }
      cancelOutcomeRef.current = { runId, outcome: 'UNKNOWN' }
      setError(
        'The Stop result is unknown. The response was aborted; reload the conversation before continuing.',
      )
      setStatus('unknown')
      updateAssistant(runId, { state: 'unknown' })
      controller.abort()
    }
  }

  async function newChat() {
    if (isBusy || creatingConversation || submitInFlightRef.current) {
      return
    }
    setCreatingConversation(true)
    controllerRef.current?.abort()
    controllerRef.current = null
    activeRunRef.current = null
    setError('')
    setRenaming(false)
    autoScrollRef.current = true
    setStatus('idle')
    const createController = new AbortController()
    const authGeneration = authGenerationRef.current
    createConversationControllerRef.current = createController
    try {
      const created = await requestCreateConversation(
        createController.signal,
        newPurpose,
        newPurpose === 'RAG' ? newKnowledgeBaseId : null,
      )
      if (!mountedRef.current || authGenerationRef.current !== authGeneration) {
        return
      }
      setConversations((current) => [created, ...current])
      setActiveConversationId(created.id)
      activeConversationRef.current = created.id
      historyRequestRef.current++
      setMessages([])
      setMessage('')
      setLoadingHistory(false)
    } catch (caught) {
      if (
        authGenerationRef.current === authGeneration &&
        !(caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        if (handleAuthFailure(caught)) {
          return
        }
        setError('A new conversation could not be created.')
      }
    } finally {
      if (createConversationControllerRef.current === createController) {
        createConversationControllerRef.current = null
        setCreatingConversation(false)
      }
    }
  }

  async function deleteConversation(conversationId: string) {
    if (isBusy) {
      return
    }
    const generation = authGenerationRef.current
    const signal =
      accountControllerRef.current?.signal ?? new AbortController().signal
    try {
      await requestDeleteConversation(conversationId, signal)
      if (!isCurrentAccount(generation)) {
        return
      }
      const remaining = conversations.filter((item) => item.id !== conversationId)
      setConversations(remaining)
      if (activeConversationRef.current === conversationId) {
        if (remaining.length > 0) {
          await selectConversation(remaining[0].id, signal, generation)
        } else {
          setActiveConversationId(null)
          activeConversationRef.current = null
          setMessages([])
          setStatus('idle')
        }
      }
    } catch (caught) {
      if (
        isCurrentAccount(generation) &&
        !(caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        if (handleAuthFailure(caught)) {
          return
        }
        setError('The conversation could not be deleted.')
      }
    }
  }

  function beginRename() {
    if (activeConversation === null || isBusy) {
      return
    }
    setRenameValue(activeConversation.title)
    setRenaming(true)
  }

  async function saveRename(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (activeConversation === null || renameValue.trim() === '') {
      return
    }
    const generation = authGenerationRef.current
    const signal =
      accountControllerRef.current?.signal ?? new AbortController().signal
    try {
      const updated = await requestRenameConversation(
        activeConversation.id,
        renameValue.trim(),
        signal,
      )
      if (!isCurrentAccount(generation)) {
        return
      }
      setConversations((current) =>
        current.map((item) => (item.id === updated.id ? updated : item)),
      )
      setRenaming(false)
      setError('')
    } catch (caught) {
      if (
        isCurrentAccount(generation) &&
        !(caught instanceof DOMException && caught.name === 'AbortError')
      ) {
        if (handleAuthFailure(caught)) {
          return
        }
        setError('The conversation title could not be updated.')
      }
    }
  }

  if (auth === 'checking') {
    return (
      <main className="login-shell">
        <section className="login-panel" aria-live="polite">
          <p className="eyebrow">Ragent Next</p>
          <h1>Local Chat</h1>
          <p>Checking the local session…</p>
        </section>
      </main>
    )
  }

  if (auth === 'anonymous') {
    return (
      <main className="login-shell">
        <section className="login-panel">
          <p className="eyebrow">Ragent Next · Local accounts</p>
          <h1>Sign in</h1>
          <p>
            Accounts and conversations stay on this machine.
            {mode === 'LIVE'
              ? ' This product mode can send explicitly submitted non-sensitive text and selected history to an external Provider.'
              : ' This mode uses synthetic data only.'}
          </p>
          <form className="login-form" onSubmit={login}>
            <label htmlFor="username">Username</label>
            <input
              id="username"
              name="username"
              autoComplete="username"
              value={loginUsername}
              onChange={(event) => setLoginUsername(event.target.value)}
              disabled={loggingIn}
              required
            />
            <label htmlFor="password">Password</label>
            <input
              id="password"
              name="password"
              type="password"
              autoComplete="current-password"
              value={loginPassword}
              onChange={(event) => setLoginPassword(event.target.value)}
              disabled={loggingIn}
              required
            />
            {loginError !== '' && (
              <p className="error-message" role="alert">
                {loginError}
              </p>
            )}
            <button type="submit" disabled={loggingIn}>
              {loggingIn ? 'Signing in…' : 'Sign in'}
            </button>
          </form>
        </section>
      </main>
    )
  }

  return (
    <main className="app-shell">
      <aside className="sidebar" aria-label="Conversations">
        <div>
          <p className="eyebrow">Ragent Next · {modeLabel}</p>
          <h1>Local Chat</h1>
          <p className="signed-in">Signed in as {username}</p>
        </div>
        <nav className="workspace-switch" aria-label="Workspace">
          <button
            type="button"
            className={view === 'chat' ? 'workspace-tab active' : 'workspace-tab'}
            aria-pressed={view === 'chat'}
            onClick={() => {
              setView('chat')
              void refreshKnowledgeBases()
            }}
          >
            Chat
          </button>
          <button
            type="button"
            className={view === 'knowledge' ? 'workspace-tab active' : 'workspace-tab'}
            aria-pressed={view === 'knowledge'}
            onClick={() => setView('knowledge')}
          >
            Knowledge
          </button>
        </nav>
        {view === 'chat' ? (
          <>
        <div className="new-chat-options">
          <label htmlFor="new-purpose">New conversation type</label>
          <select
            id="new-purpose"
            value={newPurpose}
            onChange={(event) => setNewPurpose(event.target.value as 'CHAT' | 'RAG')}
            disabled={isBusy || creatingConversation}
          >
            <option value="CHAT">Chat</option>
            <option value="RAG">Knowledge Q&amp;A</option>
          </select>
          {newPurpose === 'RAG' && (
            <>
              <label htmlFor="new-knowledge-base">Knowledge base</label>
              <select
                id="new-knowledge-base"
                value={newKnowledgeBaseId}
                onChange={(event) => setNewKnowledgeBaseId(event.target.value)}
                disabled={isBusy || creatingConversation || knowledgeBases.length === 0}
                required
              >
                {knowledgeBases.length === 0 ? (
                  <option value="">Create a knowledge base first</option>
                ) : (
                  knowledgeBases.map((base) => (
                    <option key={base.id} value={base.id}>
                      {base.name}
                    </option>
                  ))
                )}
              </select>
            </>
          )}
        </div>
        <button
          type="button"
          className="new-chat-button"
          onClick={() => void newChat()}
          disabled={
            isBusy ||
            creatingConversation ||
            (newPurpose === 'RAG' && newKnowledgeBaseId === '')
          }
        >
          New chat
        </button>
        <ul className="conversation-list">
          {conversations.map((conversation) => (
            <li key={conversation.id}>
              <button
                type="button"
                className={
                  conversation.id === activeConversationId
                    ? 'conversation-item active'
                    : 'conversation-item'
                }
                onClick={() => void selectConversation(conversation.id)}
                disabled={isBusy}
              >
                <span>{conversation.title}</span>
                <small>{conversation.purpose === 'RAG' ? 'Knowledge Q&A' : 'Chat'}</small>
              </button>
              <button
                type="button"
                className="delete-conversation"
                aria-label={`Delete ${conversation.title}`}
                onClick={() => void deleteConversation(conversation.id)}
                disabled={isBusy}
              >
                Delete
              </button>
            </li>
          ))}
        </ul>
          </>
        ) : (
          <p className="workspace-note">
            Account-private TXT and Markdown knowledge. Text is shown as plain source;
            Markdown HTML and external resources are never executed.
          </p>
        )}
        <div className="sidebar-footer">
          <p>
            Persistent private history. Current mode: <strong>{mode}</strong>.
            {runtime?.syntheticDataOnly
              ? ' Synthetic data only.'
              : ' Non-sensitive text only; messages and selected history are sent externally.'}
          </p>
          <button
            type="button"
            className="secondary-button"
            onClick={() => void logout()}
            disabled={loggingOut}
          >
            {loggingOut ? 'Signing out…' : 'Sign out'}
          </button>
        </div>
      </aside>

      {view === 'knowledge' ? (
        <KnowledgeWorkspace
          accountGeneration={accountGeneration}
          onUnauthorized={handleKnowledgeUnauthorized}
        />
      ) : (
      <section className="chat-panel" aria-label={`${modeLabel} Chat`}>
        <header className="page-header">
          <p className="eyebrow">Private conversation</p>
          {renaming ? (
            <form className="rename-form" onSubmit={saveRename}>
              <input
                aria-label="Conversation title"
                value={renameValue}
                onChange={(event) => setRenameValue(event.target.value)}
                maxLength={200}
                disabled={isBusy}
                required
              />
              <button type="submit" disabled={isBusy || renameValue.trim() === ''}>
                Save
              </button>
              <button
                type="button"
                className="secondary-button"
                onClick={() => setRenaming(false)}
              >
                Cancel
              </button>
            </form>
          ) : (
            <div className="title-row">
              <h2>{activeConversation?.title ?? 'New chat'}</h2>
              {activeConversation && (
                <button
                  type="button"
                  className="secondary-button rename-button"
                  onClick={beginRename}
                  disabled={isBusy}
                >
                  Rename
                </button>
              )}
            </div>
          )}
          <p>
            {runtime?.syntheticDataOnly
              ? 'Ask synthetic questions.'
              : 'Submit only ordinary, non-sensitive text.'}{' '}
            Successful turns persist and reappear after refresh or restart.
          </p>
        </header>

        <section className="runtime-status" aria-label="Model status">
          <span>
            <strong>{runtime?.provider ?? 'local'}</strong> /{' '}
            {runtime?.model ?? mode ?? 'unknown'}
          </span>
          <span>
            Authorization:{' '}
            {modelStatusState === 'current'
              ? (modelStatus?.authorizationState ?? 'unknown')
              : modelStatusState === 'checking'
                ? 'checking'
                : 'unknown (stale)'}
          </span>
          <span>
            Expires:{' '}
            {modelStatusState === 'current'
              ? formatTime(modelStatus?.expiresAt)
              : 'unknown'}
          </span>
          {runtimeState === 'error' && (
            <span className="error-message" role="alert">
              Runtime mode is unavailable. Sending is disabled.
            </span>
          )}
          {modelStatusState === 'stale' && mode !== 'FAKE' && (
            <span className="error-message" role="alert">
              Authorization and budget status is stale; the server remains the
              final authority.
            </span>
          )}
          {modelStatus &&
            modelStatusState === 'current' &&
            modelStatus.mode !== 'FAKE' && (
            <>
              <span>
                Estimated budget: {formatUsd(modelStatus.estimatedSettledUsd)} settled
                + {formatUsd(modelStatus.unreleasedReservationUsd)} reserved /{' '}
                {formatUsd(modelStatus.maxCostUsd)}
              </span>
              <span>Available estimate: {formatUsd(modelStatus.availableUsd)}</span>
              <span>
                Unknown reservations: {modelStatus.unknownReservations}; supplier
                bill: {modelStatus.actualProviderBill}
              </span>
            </>
            )}
        </section>

        {mode === 'LIVE' && (
          <section className="provider-disclosure" aria-label="External Provider notice">
            <strong>External Provider transmission</strong>
            <p>
              This message and the selected earlier successful turns will be sent
              to {runtime?.provider ?? 'the configured Provider'}. Do not submit
              sensitive information, private documents, or real business records.
              Keyword filtering cannot reliably identify every sensitive input.
              {selectedPurpose === 'RAG' && (
                <>
                  {' '}The retrieved original text from the selected knowledge base
                  will also be sent to the Provider.
                </>
              )}
            </p>
            {modelStatus && modelStatus.authorizationState !== 'ACTIVE' && (
              <p className="error-message" role="alert">
                Real Live is unavailable: authorization state is{' '}
                {modelStatus.authorizationState}.
              </p>
            )}
            <p className="live-send-policy">
              Each send requires the explicit “Confirm and send Live” action and
              authorizes only that request.
            </p>
          </section>
        )}

        <div
          className="conversation-viewport"
          data-testid="conversation-viewport"
          ref={conversationViewportRef}
          onScroll={handleConversationScroll}
        >
          {loadingHistory ? (
            <p className="history-status" aria-live="polite">
              Loading conversation history…
            </p>
          ) : (
            <div className="conversation" aria-live="polite">
            {messages.length === 0 && (
              <p className="empty-state">
                {runtime?.syntheticDataOnly
                  ? 'Start the conversation with a synthetic question.'
                  : 'Start with an ordinary, non-sensitive message.'}
              </p>
            )}
            {messages.map((item) => (
              <article
                key={item.id}
                className={`message ${item.role}-message message-${item.state ?? 'complete'}`}
                data-testid={
                  item.role === 'assistant' ? 'assistant-message' : undefined
                }
              >
                <span className="message-role">
                  {item.role === 'user' ? 'You' : modeLabel}
                </span>
                {item.role === 'assistant' ? (
                  item.text ? (
                    <MarkdownContent text={item.text} />
                  ) : (
                    <p>
                      {item.state === 'streaming'
                        ? 'Waiting for the first chunk…'
                        : ''}
                    </p>
                  )
                ) : (
                  <p>{item.text}</p>
                )}
                {item.role === 'assistant' && item.state !== 'streaming' && (
                  <span className="message-state">{item.state}</span>
                )}
                {item.role === 'assistant' &&
                  item.state === 'complete' &&
                  item.usage && (
                    <span className="message-usage">
                      {item.usage.known
                        ? `Usage: ${item.usage.inputTokens ?? '?'} in / ${item.usage.outputTokens ?? '?'} out`
                        : 'Usage: N/A (unknown)'}
                    </span>
                  )}
                {item.role === 'assistant' &&
                  item.state === 'complete' &&
                  item.citations &&
                  item.citations.length > 0 && (
                    <ul className="citation-list" aria-label="Answer sources">
                      {item.citations.map((citation) => (
                        <li key={`${citation.index}-${citation.chunkId}`}>
                          [{citation.index}] {citation.filename} at characters{' '}
                          {citation.startOffset}–{citation.endOffset}
                          {'deleted' in citation && citation.deleted
                            ? ' · source deleted'
                            : ''}
                          {'historicalVersion' in citation &&
                          citation.historicalVersion
                            ? ' · historical version'
                            : ''}
                        </li>
                      ))}
                    </ul>
                  )}
              </article>
            ))}
            </div>
          )}
        </div>

        <form className="composer" data-testid="composer" onSubmit={submit}>
          <label htmlFor="message">Message</label>
          <textarea
            id="message"
            value={message}
            onChange={(event) => updateMessage(event.target.value)}
            placeholder="Try: Summarize the purpose of this project"
            rows={4}
            disabled={isBusy || creatingConversation || loadingHistory}
          />
          <div className="form-footer">
            <span className="character-count">
              {messageLength} / {maxInputCodePoints}
            </span>
            <div className="button-row">
              {isBusy && (
                <button
                  type="button"
                  className="secondary-button stop-button"
                  data-testid="stop-button"
                  onClick={() => void stop()}
                  disabled={status === 'stopping'}
                >
                  {status === 'stopping' ? 'Stopping…' : 'Stop'}
                </button>
              )}
              <button
                type="submit"
                data-testid="send-button"
                disabled={
                  isBusy ||
                  creatingConversation ||
                  loadingHistory ||
                  message.trim() === '' ||
                  messageLength > maxInputCodePoints ||
                  !liveReady
                }
              >
                {status === 'stopping'
                  ? 'Stopping…'
                  : status === 'streaming'
                    ? 'Waiting…'
                    : mode === 'LIVE'
                      ? 'Confirm and send Live'
                      : 'Send'}
              </button>
            </div>
          </div>
        </form>

        <div className="status-row">
          <span
            className={`status status-${status}`}
            data-testid="chat-status"
            role="status"
          >
            {STATUS_LABELS[status]}
          </span>
          {error !== '' && <span className="error-message">{error}</span>}
        </div>
      </section>
      )}
    </main>
  )
}

export default App
