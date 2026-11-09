export interface RuntimeToggle {
  key: string
  name: string
  enabled: boolean
  description: string
  /** 当前部署无法在运行期打开；关闭方向仍可能允许。 */
  locked?: boolean
  lockedReason?: string
}

export interface RuntimeValue {
  key: string
  name: string
  value: string
  options: string[]
  description: string
}

/** 数值型运行期设置：范围与步长由服务端给，前端不写死。 */
export interface RuntimeNumber {
  key: string
  name: string
  value: number
  min: number
  max: number
  step: number
  unit: string
  description: string
}

export interface ReadonlySetting {
  key: string
  name: string
  value: string
  description: string
}

export interface SettingsStatus {
  dynamicToggles: RuntimeToggle[]
  dynamicValues: RuntimeValue[]
  dynamicNumbers: RuntimeNumber[]
  readonlySettings: ReadonlySetting[]
  /** 制作与付费能力开关，和通用运行期开关分开展示。 */
  productionToggles: RuntimeToggle[]
  billing: BillingSettings
}

export interface PriceRange {
  key: string
  name: string
  unit: string
  lowCny: number | string
  highCny: number | string
  note: string
}

export interface BillingSettings {
  usdToCny: number | string
  /** LIVE / CACHED / CONFIG_FALLBACK */
  source: string
  /** 本地成功获取时间；从未成功时为「尚未获取」 */
  fetchedAt: string
  stale: boolean
  note: string
  /** 最近一次刷新失败的原因（如「连接超时（5s）」「HTTP 503」），成功时为 null */
  lastError?: string | null
  /** 最近一次失败时间（ISO instant），从未失败为 null */
  lastFailureAt?: string | null
  ranges: PriceRange[]
}

export type ConnectivityStatus = 'UP' | 'DOWN' | 'DISABLED' | 'UNKNOWN'

export interface ConnectivityItem {
  key: string
  name: string
  status: ConnectivityStatus
  message: string
}

export interface ConnectivityCheckResult {
  items: ConnectivityItem[]
}

// ═══ P1-4: 用户 LLM/Embedding 配置 ═══

export type UserLlmConfigProvider = 'DEEPSEEK' | 'OPENAI' | 'SILICONFLOW' | 'CUSTOM'

/** 用户 LLM 配置记录（API Key 为脱敏值） */
export type UserLlmConfigRecord = {
  configId: string
  userId: string
  provider: UserLlmConfigProvider
  activeForText: boolean
  llmBaseUrl: string | null
  /** 脱敏后的 LLM API Key，如 sk-****j8x2 */
  llmApiKeyMasked: string | null
  llmModelName: string | null
  embeddingBaseUrl: string | null
  /** 脱敏后的 Embedding API Key */
  embeddingApiKeyMasked: string | null
  embeddingModelName: string | null
  createTime: string
  updateTime: string
}

/** 后续文本调用实际使用的模型和端点，不包含密钥。 */
export type CurrentTextModel = {
  configId: string | null
  source: 'ENVIRONMENT' | 'SAVED_CONFIG'
  provider: string | null
  modelName: string
  baseUrl: string
}

/** 保存用户 LLM 配置的请求参数 */
export type UserLlmConfigSavePayload = {
  provider: string
  llmBaseUrl?: string
  /** LLM API Key 明文，为空时不修改已有配置 */
  llmApiKey?: string
  llmModelName?: string
  embeddingBaseUrl?: string
  /** Embedding API Key 明文，为空时不修改已有配置 */
  embeddingApiKey?: string
  embeddingModelName?: string
}

/** LLM 连通性测试结果 */
export type UserLlmConfigTestResult = {
  success: boolean
  elapsedMs: number
  response?: string
  error?: string
}
