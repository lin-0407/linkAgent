import { isRecord } from '@/features/creator/composables/creatorWorkspaceUtils'

const sourceLabels = new Map([
  ['COMMENT', '评论'],
  ['DANMAKU', '弹幕'],
  ['COMMENT_SAMPLE', '粘贴的评论样本'],
  ['DANMAKU_SAMPLE', '粘贴的弹幕样本'],
])

export type FeedbackQuote = {
  ref: string
  label: string
  context: string
  content: string
}

export function readFeedbackQuotes(value?: string | null) {
  const quotes = new Map<string, FeedbackQuote>()
  if (!value) return quotes
  try {
    const entries: unknown = JSON.parse(value)
    if (!isRecord(entries)) return quotes
    const counts = new Intl.NumberFormat('zh-CN')
    for (const [ref, quote] of Object.entries(entries)) {
      if (!isRecord(quote) || typeof quote.content !== 'string' || !quote.content.trim()) continue
      const label = typeof quote.sourceType === 'string' ? sourceLabels.get(quote.sourceType) : undefined
      if (!label) continue
      const context = [
        typeof quote.occurTimeText === 'string' && quote.occurTimeText
          ? (quote.sourceType === 'DANMAKU' ? '片中 ' : '') + quote.occurTimeText
          : '',
        typeof quote.likeCount === 'number' && quote.likeCount > 0 ? `${counts.format(quote.likeCount)} 赞` : '',
        quote.excerpt === true ? '节选' : '',
      ].filter(Boolean).join(' · ')
      quotes.set(ref, { ref, label, context, content: quote.content })
    }
  } catch {
    // 历史报告可能没有原文快照，建议仍然可以打开。
  }
  return quotes
}

export function quotesForFeedbackAction(action: unknown, sources: Map<string, FeedbackQuote>) {
  if (!isRecord(action) || !Array.isArray(action.evidenceRefs)) return []
  return [...new Set(action.evidenceRefs)].flatMap((ref) => {
    const quote = typeof ref === 'string' ? sources.get(ref) : undefined
    return quote ? [quote] : []
  })
}
