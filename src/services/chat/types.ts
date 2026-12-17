import type { TranslationMessage } from '../../i18n/index.js'
import type { ApiErrorKind } from '../api/client.js'
import type { ModelSelection, ReasoningEffort } from '../modelSettings.js'
import type {
  ChatModel,
  ContextInjection,
  LocalToolEvent,
  MessageUsage,
  ServerToolBlock,
  StopDetails,
  StopReason,
  StepMetrics,
  RecordedTool,
  WorkspaceInstructionState,
  WorkspaceInstructionNote,
  TextCitation,
} from '../api/types.js'

/**
 * 消息附件。id 是本地标识（IndexedDB files 表的主键，原件按它存储，所有引用同一 id 的消息共用一份），
 * 导入的附件沿用导出产物里的文件 ID；本地没有原件的附件只展示文件名，不进入请求。
 * serverId 是 Files API 返回的 file_id，导入的数据或尚未上传成功的文件为 null，发送前补传。
 */
export type FileAttachment = {
  id: string
  serverId: string | null
  /** 当前 serverId 对应的上传图片已确认符合长边限制。旧记录缺少此字段。 */
  imageSizeChecked?: boolean
  name: string
  size: number
  /** 附件类别；导入时沿用归档的 is_image，不由 MIME 识别结果决定。 */
  isImage: boolean
  /** 具体 MIME；导入时没有原件或无法识别的为空字符串，不影响图片身份。 */
  mimeType: string
}

/** 本地消息的分支关系；字段缺省时按线性消息列表处理。 */
type MessageBranch = {
  parentId?: string | null
  /** 当前选中的下一条消息；切换版本时保留每条分支原有的选择。 */
  selectedChildId?: string
}

export type UserMessage = MessageBranch & {
  id: string
  role: 'user'
  scheduledReadOnly?: boolean
  origin?: 'recovery' | 'goal' | 'job' | 'relay' | 'schedule'
  content: string
  files: FileAttachment[]
  createdAt: number
}

/** 思考块：thinking_delta 累积，签名随 signature_delta 到达；历史轮次的思考服务端会丢弃，不回传 */
export type ThinkingPart = {
  type: 'thinking'
  thinking: string
  signature?: string
  /** content_block_start 的时间；没有事件时间的历史块缺省 */
  startedAt?: number
  /** content_block_stop（或回复结束）的时间 */
  endedAt?: number
  /** 仅有耗时、没有事件时间时保存秒数。 */
  elapsedSeconds?: number
}

/** 文本块：text_delta 累积，citations_delta 追加引用 */
export type TextPart = {
  type: 'text'
  text: string
  citations?: TextCitation[]
  /** 服务端提示文案，仅用于展示，不作为模型回答参与上下文或续写。 */
  isTemplate?: boolean
}

/** 服务端工具调用与结果块按协议原样保存；历史请求只回传 read_link 调用与结果 */
export type ReplyBlock = ThinkingPart | TextPart | ServerToolBlock | LocalToolEvent

/**
 * pending：已发出请求，还没收到事件；streaming：正在接收；
 * done：收到 message_stop；stopped：用户停止或页面关闭；error：请求或流出错
 */
export type ReplyStatus = 'pending' | 'streaming' | 'done' | 'stopped' | 'error'

export type AssistantMessage = MessageBranch & {
  id: string
  role: 'assistant'
  recovery?: { unknown: string[]; at: number; continuation?: boolean }
  /** Lengths before this run. A continuation appends to these exact boundaries. */
  checkpoint?: {
    runId: string
    blocks: number
    steps: number
    tools: number
    contexts: number
    instructions: number
    prefix: boolean
    continuation: boolean
    workspaceInstructions?: WorkspaceInstructionState
  }
  createdAt: number
  /** 未记录模型时为 null，续写使用当前默认模型。 */
  model: ChatModel | null
  /** 请求时是否开启深度思考 */
  thinking?: boolean
  reasoningEffort?: ReasoningEffort
  /** 请求时是否声明 deepseek_web_search；关闭时仍声明 deepseek_read_url */
  search?: boolean
  /** 本轮请求的系统信息快照；各回答版本独立保存，续写沿用。历史消息中缺省的快照保持为空。 */
  latestReminder?: string
  /** Model history kept separately from the blocks rendered in chat. */
  agentContext?: { source: string; text: string }[]
  toolResults?: RecordedTool[]
  workspaceInstructions?: WorkspaceInstructionState
  instructionNotes?: WorkspaceInstructionNote[]
  contextInjections?: ContextInjection[]
  /** Timestamp of the last recorded model message or tool result. */
  contextEventAt?: number
  contextTimeZones?: string[]
  /** 是否允许作为续写前缀；仍需满足回复状态与内容限制。 */
  prefix: boolean
  status: ReplyStatus
  /** 可识别的内容块按接收顺序排列；续写产生的块追加在已有块之后 */
  blocks: ReplyBlock[]
  /** DSH 归档中每个 Agent 步骤在 blocks 的起点，含没有可展示内容的步骤。 */
  assistantStepStarts?: number[]
  /** Completed model steps, including steps that produced only tool calls. */
  stepMetrics?: StepMetrics[]
  /** Billed usage from earlier requests when the same reply was continued. */
  earlierUsage?: MessageUsage
  /** Last request's model capacity and local estimate of its prompt-side messages. */
  contextSample?: { window: number; messageTokens?: number; systemTokens?: number; toolTokens?: number }
  /** Tool wall time from imported transcripts. Native tools carry their own durations. */
  toolMs?: number
  stopReason?: StopReason
  stopDetails?: StopDetails
  /** 最近一次请求的用量，续写后更新 */
  usage?: MessageUsage
  /** 当前流式请求开始时间，续写会重新计时。 */
  startedAt?: number
  /** 本次生成用时，历史或外部导入回复可能没有记录。 */
  durationMs?: number
  /** 本轮结束时间，旧记录使用可用的生成时间或消息时间。 */
  completedAt?: number
  error?: {
    /** upload：发送前补传附件失败，请求没有发出 */
    kind: ApiErrorKind | 'upload'
    message: string
    status?: number
    localMessage?: TranslationMessage
    /** 仅 upload：重新上传是否可能成功（网络、限流、服务端繁忙）；过大、格式不支持为 false */
    retryable?: boolean
  }
}

export type Message = UserMessage | AssistantMessage

export type ContextSummary = {
  text: string
  /** 对应可发送历史的开头；回复续写会新增块，旧摘要随之失效。 */
  covered: { replyId: string; blocks: number }[]
}

export type Goal = {
  id: string
  revision: number
  objective: string
  phase: 'active' | 'paused' | 'blocked' | 'complete'
  roundsStarted: number
  maxGoalRounds: number
  blockedReason?: { code: string; message: string }
  activation: 'armed' | 'disarmed'
}

/** Local links are informational. They never restore a process, policy or tool connection. */
export type SessionRelation = {
  parentId: string
  kind: 'subagent' | 'team' | 'workflow'
  label?: string
}

export type Collaboration = { mode: 'agents' | 'team'; limit: number; depth: number }

export type Session = {
  collaboration?: Collaboration
  relation?: SessionRelation
  id: string
  title: string
  createdAt: number
  updatedAt: number
  /** 包含所有分支的消息，按创建顺序存储。 */
  messages: Message[]
  presetId?: string
  filePolicy?: import('../agentSettings.js').FilePolicy
  goal?: Goal
  contextSummary?: ContextSummary
  modelSelection?: ModelSelection
  /** 缺省的旧会话和导入会话属于默认工作区。 */
  workspaceId?: string
  pinned?: boolean
  archived?: boolean
  /** undefined 表示线性消息列表；null 表示空会话。 */
  rootMessageId?: string | null
}

/** 会话列表元数据；消息只在打开会话时加载。 */
export type SessionSummary = Pick<
  Session,
  'id' | 'title' | 'createdAt' | 'updatedAt' | 'workspaceId' | 'pinned' | 'archived' | 'relation'
>
export type SessionListPatch = Partial<Pick<SessionSummary, 'title' | 'pinned' | 'archived'>>

/** 显式提取字段，避免将完整会话的消息带进列表。 */
export const toSessionSummary = (session: SessionSummary): SessionSummary => ({
  id: session.id,
  title: session.title,
  ...(session.relation ? { relation: session.relation } : {}),
  createdAt: session.createdAt,
  updatedAt: session.updatedAt,
  ...(session.workspaceId === undefined ? {} : { workspaceId: session.workspaceId }),
  pinned: session.pinned ?? false,
  archived: session.archived ?? false,
})
