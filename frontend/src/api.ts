import { requestChatConfig } from './chat/chatStream'

export type Me = {
  username: string
}

export type ConversationSummary = {
  id: string
  title: string
  mode: 'FAKE' | 'STUB' | 'LIVE'
  createdAt: string
  updatedAt: string
}

export type RuntimeStatus = {
  mode: 'FAKE' | 'STUB' | 'LIVE'
  syntheticDataOnly: boolean
  externalProviderTransmission: boolean
  provider: string
  model: string
  dataPolicy: string
  authorizationState: string
  validFrom: string | null
  expiresAt: string | null
  maxCalls: number | null
  usedCalls: number
  maxInputTokensPerCall: number | null
  maxOutputTokensPerCall: number | null
  deadlineMs: number | null
  maxCostUsd: string | null
  estimatedSettledUsd: string | null
  unreleasedReservationUsd: string | null
  availableUsd: string | null
  unknownReservations: number
  actualProviderBill: string
}

export type TurnRecord = {
  sequence: number
  userMessage: string
  assistantMessage: string
  createdAt: string
}

export type PageResult<T> = {
  items: T[]
  total: number
  page: number
  size: number
}

export class ApiError extends Error {
  readonly status: number
  readonly code: string | null

  constructor(status: number, code: string | null, message: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
  }
}

async function problem(response: Response): Promise<ApiError> {
  let code: string | null = null
  try {
    const body = (await response.json()) as { code?: unknown }
    if (typeof body.code === 'string') {
      code = body.code
    }
  } catch {
    // Content is replaced by a bounded local message.
  }
  return new ApiError(response.status, code, 'The local request failed.')
}

async function csrfHeaders(signal: AbortSignal): Promise<Record<string, string>> {
  const nonce = await requestChatConfig(signal)
  return { [nonce.headerName]: nonce.token }
}

export async function requestMe(signal: AbortSignal): Promise<Me | null> {
  const response = await fetch('/api/auth/me', {
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
    signal,
  })
  if (response.status === 401) {
    return null
  }
  if (!response.ok) {
    throw await problem(response)
  }
  const me = (await response.json()) as Partial<Me>
  if (typeof me.username !== 'string') {
    throw new ApiError(response.status, 'invalid_me', 'The account response was invalid.')
  }
  return { username: me.username }
}

export async function requestLogin(
  username: string,
  password: string,
  signal: AbortSignal,
): Promise<Me> {
  const headers = await csrfHeaders(signal)
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    cache: 'no-store',
    credentials: 'same-origin',
    headers: {
      Accept: 'application/json',
      'Content-Type': 'application/x-www-form-urlencoded',
      ...headers,
    },
    body: new URLSearchParams({ username, password }).toString(),
    signal,
  })
  if (!response.ok) {
    throw await problem(response)
  }
  const me = (await response.json()) as Partial<Me>
  if (typeof me.username !== 'string') {
    throw new ApiError(response.status, 'invalid_login', 'The login response was invalid.')
  }
  return { username: me.username }
}

export async function requestLogout(signal: AbortSignal): Promise<void> {
  const headers = await csrfHeaders(signal)
  const response = await fetch('/api/auth/logout', {
    method: 'POST',
    cache: 'no-store',
    credentials: 'same-origin',
    headers,
    signal,
  })
  if (!response.ok) {
    throw await problem(response)
  }
}

export async function requestConversations(signal: AbortSignal): Promise<ConversationSummary[]> {
  const response = await fetch('/api/conversations?page=0&size=50', {
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
    signal,
  })
  if (!response.ok) {
    throw await problem(response)
  }
  const page = (await response.json()) as Partial<PageResult<ConversationSummary>>
  if (!Array.isArray(page.items)) {
    throw new ApiError(response.status, 'invalid_conversations', 'The conversation list was invalid.')
  }
  return page.items
}

export async function requestChatStatus(signal: AbortSignal): Promise<RuntimeStatus> {
  const response = await fetch('/api/chat/status', {
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
    signal,
  })
  if (!response.ok) {
    throw await problem(response)
  }
  const status = (await response.json()) as Partial<RuntimeStatus>
  if (
    !['FAKE', 'STUB', 'LIVE'].includes(status.mode ?? '') ||
    typeof status.authorizationState !== 'string' ||
    typeof status.provider !== 'string' ||
    typeof status.model !== 'string' ||
    typeof status.unknownReservations !== 'number' ||
    typeof status.actualProviderBill !== 'string'
  ) {
    throw new ApiError(
      response.status,
      'invalid_status',
      'The model status response was invalid.',
    )
  }
  return status as RuntimeStatus
}

export async function requestCreateConversation(
  signal: AbortSignal,
): Promise<ConversationSummary> {
  const headers = await csrfHeaders(signal)
  const response = await fetch('/api/conversations', {
    method: 'POST',
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json', ...headers },
    signal,
  })
  if (!response.ok) {
    throw await problem(response)
  }
  return (await response.json()) as ConversationSummary
}

export async function requestTurns(
  conversationId: string,
  signal: AbortSignal,
): Promise<TurnRecord[]> {
  const response = await fetch(
    `/api/conversations/${encodeURIComponent(conversationId)}/turns?page=0&size=50`,
    {
      cache: 'no-store',
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
      signal,
    },
  )
  if (!response.ok) {
    throw await problem(response)
  }
  const page = (await response.json()) as Partial<PageResult<TurnRecord>>
  if (!Array.isArray(page.items)) {
    throw new ApiError(response.status, 'invalid_turns', 'The conversation history was invalid.')
  }
  return page.items
}

export async function requestDeleteConversation(
  conversationId: string,
  signal: AbortSignal,
): Promise<void> {
  const headers = await csrfHeaders(signal)
  const response = await fetch(
    `/api/conversations/${encodeURIComponent(conversationId)}`,
    {
      method: 'DELETE',
      cache: 'no-store',
      credentials: 'same-origin',
      headers,
      signal,
    },
  )
  if (!response.ok && response.status !== 204) {
    throw await problem(response)
  }
}

export async function requestRenameConversation(
  conversationId: string,
  title: string,
  signal: AbortSignal,
): Promise<ConversationSummary> {
  const headers = await csrfHeaders(signal)
  const response = await fetch(
    `/api/conversations/${encodeURIComponent(conversationId)}`,
    {
      method: 'PATCH',
      cache: 'no-store',
      credentials: 'same-origin',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
        ...headers,
      },
      body: JSON.stringify({ title }),
      signal,
    },
  )
  if (!response.ok) {
    throw await problem(response)
  }
  return (await response.json()) as ConversationSummary
}
