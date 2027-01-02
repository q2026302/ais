export interface AssistantDrawSuggestion {
  prompt: string
  size?: string
  quality?: string
  format?: string
}

export interface DrawParseOptions {
  size?: string[]
  quality?: string[]
  format?: string[]
}

export function parseAssistantDrawSuggestion(
  text: string,
  options?: DrawParseOptions,
): AssistantDrawSuggestion {
  const source = text.trim()
  if (!source) return { prompt: '' }

  const prompt = extractPromptFromAssistantText(source)
  return {
    prompt: prompt || source,
    size: extractSize(source, options?.size),
    quality: extractQuality(source, options?.quality),
    format: extractFormat(source, options?.format),
  }
}

export function extractPromptFromAssistantText(text: string): string {
  const codeBlock = text.match(/```(?:[a-zA-Z-]+)?\s*([\s\S]*?)```/)
  if (codeBlock?.[1]?.trim()) {
    return stripPromptLabel(codeBlock[1].trim())
  }

  const lines = text
    .replace(/```/g, '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)

  const labelIndex = lines.findIndex((line) => isPromptLabelLine(line))
  if (labelIndex >= 0) {
    const firstLine = stripPromptLabel(lines[labelIndex] || '')
    const collected: string[] = []
    if (firstLine) collected.push(firstLine)

    for (let i = labelIndex + 1; i < lines.length; i++) {
      const line = lines[i] || ''
      if (isConfigOrAdviceLine(line)) break
      collected.push(cleanListPrefix(line))
    }

    const result = collected.join('\n').trim()
    if (result) return result
  }

  const filtered = lines
    .map(cleanListPrefix)
    .filter((line) => !isConfigOrAdviceLine(line))
    .join('\n')
    .trim()

  return filtered || text.trim()
}

export function extractPromptCandidates(text: string): string[] {
  const candidates: string[] = []
  const seen = new Set<string>()
  const source = text || ''

  const addCandidate = (value: string) => {
    const normalized = value.trim()
    if (normalized.length < 6 || seen.has(normalized)) return
    seen.add(normalized)
    candidates.push(normalized)
  }

  const codeBlockPattern = /```(?:[a-zA-Z0-9_-]+)?[ \t]*\r?\n?([\s\S]*?)```/g
  let match: RegExpExecArray | null
  while ((match = codeBlockPattern.exec(source)) !== null) {
    addCandidate(match[1] || '')
  }

  const lines = source
    .replace(/```(?:[a-zA-Z0-9_-]+)?[ \t]*\r?\n?[\s\S]*?```/g, '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)

  let index = 0
  while (index < lines.length) {
    const line = lines[index] || ''
    if (isConfigOrAdviceLine(line)) {
      index += 1
      continue
    }

    const inlineRemainder = promptLabelRemainder(line)
    if (inlineRemainder === null) {
      index += 1
      continue
    }

    const collected: string[] = []
    const firstLine = trimInlineConfig(inlineRemainder)
    if (firstLine) collected.push(firstLine)

    let nextIndex = index + 1
    while (nextIndex < lines.length) {
      const nextLine = lines[nextIndex] || ''
      if (isConfigOrAdviceLine(nextLine)) {
        nextIndex += 1
        continue
      }
      if (promptLabelRemainder(nextLine) !== null) break
      if (firstLine && isSectionAdviceLine(nextLine)) break
      collected.push(cleanListPrefix(nextLine))
      nextIndex += 1
    }

    const candidate = collected.join('\n').trim()
    if (candidate) addCandidate(candidate)
    index = nextIndex
  }

  return candidates
}

function extractSize(text: string, optionSet?: string[]): string | undefined {
  if (optionSet) {
    const option = optionSet.find((item) => item !== 'auto' && text.includes(item))
    if (option) return option
  }
  const match = text.match(/(?:尺寸|大小|分辨率|画幅|size)?\s*[：:]?\s*(auto|\d{3,4}\s*[x×*]\s*\d{3,4})/i)
  return match?.[1]?.replace(/\s+/g, '').replace(/[×*]/g, 'x')
}

function extractQuality(text: string, optionSet?: string[]): string | undefined {
  if (optionSet) {
    const lowerText = text.toLowerCase()
    const option = optionSet.find((item) => {
      const normalized = item.trim().toLowerCase()
      if (!normalized) return false
      if (normalized === 'high') {
        return /\bhigh\b|高质量|高清|高品质|(?:质量|品质)[：:\s]*高/.test(lowerText)
      }
      if (normalized === 'medium') {
        return /\bmedium\b|中等|标准质量|(?:质量|品质)[：:\s]*中/.test(lowerText)
      }
      if (normalized === 'low') {
        return /\blow\b|低质量|草稿|(?:质量|品质)[：:\s]*低/.test(lowerText)
      }
      if (normalized === 'hd') return /\bhd\b/.test(lowerText)
      if (normalized === 'standard') return /\bstandard\b|标准/.test(lowerText)
      if (normalized === 'auto') return /\bauto\b|自动/.test(lowerText)
      return new RegExp(`(^|[^a-z0-9])${escapeRegExp(normalized)}([^a-z0-9]|$)`, 'i').test(lowerText)
    })
    if (option) return option
  }

  const lower = text.toLowerCase()
  if (/\bhigh\b|高质量|高清|高品质|(?:质量|品质)[：:\s]*高/.test(lower)) return 'high'
  if (/\bmedium\b|中等|标准质量|(?:质量|品质)[：:\s]*中/.test(lower)) return 'medium'
  if (/\blow\b|低质量|草稿|(?:质量|品质)[：:\s]*低/.test(lower)) return 'low'
  if (/\bhd\b/.test(lower)) return 'hd'
  if (/\bstandard\b|标准/.test(lower)) return 'standard'
  if (/\bauto\b|自动/.test(lower)) return 'auto'
  return undefined
}

function extractFormat(text: string, optionSet?: string[]): string | undefined {
  const lower = text.toLowerCase()
  if (optionSet) {
    const option = optionSet.find((item) => {
      const normalized = item.trim().toLowerCase()
      return normalized && new RegExp(`(^|[^a-z0-9])${escapeRegExp(normalized)}([^a-z0-9]|$)`, 'i').test(lower)
    })
    if (option) return option
  }
  if (/\bwebp\b/.test(lower)) return 'webp'
  if (/\bpng\b|透明背景/.test(lower)) return 'png'
  if (/\bjpeg\b|\bjpg\b/.test(lower)) return 'jpeg'
  return undefined
}

function escapeRegExp(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

function isPromptLabelLine(line: string) {
  return /^(?:[-*•\d.、）)\s]*)?(?:绘图|生图|图像|图片)?\s*(?:提示词|prompt)\s*[：:]/i.test(line)
}

function promptLabelRemainder(line: string): string | null {
  const stripped = stripPromptHeadPrefix(line)
  const labelPattern = /^(?:绘图|生图|图像|图片)?\s*(?:提示词|prompt)\s*[：:]\s*/i
  if (labelPattern.test(stripped)) {
    return stripped.replace(labelPattern, '').trim()
  }
  if (isPromptLabelLine(line)) return ''
  return null
}

function stripPromptHeadPrefix(line: string) {
  return line.replace(/^(?:[-*•]|\d+[.、）)])\s*/, '').trim()
}

function stripPromptLabel(line: string) {
  return trimInlineConfig(cleanListPrefix(line)
    .replace(/^(?:绘图|生图|图像|图片)?\s*(?:提示词|prompt)\s*[：:]\s*/i, '')
    .trim())
}

function trimInlineConfig(text: string) {
  return text
    .split(/[，,；;。]\s*(?:尺寸|大小|比例|分辨率|画幅|质量|品质|格式|输出格式|size|quality|format|output_format)\s*[：:]/i)[0]
    ?.trim() || text.trim()
}

function cleanListPrefix(line: string) {
  return line.replace(/^(?:[-*•]|\d+[.、）)])\s*/, '').trim()
}

function isConfigOrAdviceLine(line: string) {
  const normalized = cleanListPrefix(line)
  return /^(?:size|quality|format|output_format)\b/i.test(normalized)
    || /^(?:尺寸|大小|比例|分辨率|画幅|质量|品质|清晰度|格式|输出格式|图片格式|参考图|源图|模型|参数|输出配置|配置)(?:\s|[：:]|$)/.test(normalized)
    || /^建议(?:尺寸|大小|比例|分辨率|画幅|质量|品质|格式|使用|配置)?(?:\s|[：:]|$)/.test(normalized)
    || /^(?:说明|备注)(?:\s|[：:]|$)/.test(normalized)
}

function isSectionAdviceLine(line: string) {
  const normalized = cleanListPrefix(line)
  return /^(?:方案|选项|候选|建议|示例|备选)\s*[一二三四五六七八九十\dA-Za-z]*\s*[：:]?$/.test(normalized)
    || /^(?:#{1,6}\s*)?(?:方案|选项|候选|建议|示例|备选)\s*[一二三四五六七八九十\dA-Za-z]+\s*[：:]?/.test(normalized)
}
