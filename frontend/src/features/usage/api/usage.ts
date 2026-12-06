import { get } from '@/shared/api/http'
import type { LlmApiCallLogFilters, LlmApiCallLogPage } from '@/features/usage/types/usage'

export function listLlmApiCallLogs(filters: LlmApiCallLogFilters) {
  return get<LlmApiCallLogPage>('/llm-usage/calls', { params: filters })
}
