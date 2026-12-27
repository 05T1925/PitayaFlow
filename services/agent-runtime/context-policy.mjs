/**
 * Per-turn dynamic context pruning, response-length planning, and
 * raw-text-free SHA-256 prefix cache stability tracking.
 */
import { createHash } from 'node:crypto'

export const DEPENDENCY_TYPES = Object.freeze({
  NONE: 'NONE',
  TOPIC: 'TOPIC',
  NEW_EXAMPLE: 'NEW_EXAMPLE',
  PRIOR_ANSWER: 'PRIOR_ANSWER',
  EXACT_QUOTE: 'EXACT_QUOTE',
  EVIDENCE: 'EVIDENCE',
})

export const PREFIX_CHANGE_REASONS = Object.freeze({
  FIRST_CALL: 'FIRST_CALL',
  APPEND: 'APPEND',
  TOOL_CHANGE: 'TOOL_CHANGE',
  SYSTEM_CHANGE: 'SYSTEM_CHANGE',
  MESSAGE_CHANGE: 'MESSAGE_CHANGE',
})

const ZH_NUMERALS = Object.freeze({
  一: 1,
  二: 2,
  两: 2,
  兩: 2,
  三: 3,
  四: 4,
  五: 5,
  六: 6,
  七: 7,
  八: 8,
  九: 9,
  十: 10,
})

const EN_NUMERALS = Object.freeze({
  one: 1,
  two: 2,
  three: 3,
  four: 4,
  five: 5,
  six: 6,
  seven: 7,
  eight: 8,
  nine: 9,
  ten: 10,
})

/** @param {string | undefined} token */
function parseSmallCount(token) {
  if (!token) return null
  const clean = token.trim().toLowerCase()
  if (/^\d+$/.test(clean)) {
    const parsed = Number.parseInt(clean, 10)
    return parsed > 0 ? parsed : null
  }
  if (Object.hasOwn(ZH_NUMERALS, clean)) return ZH_NUMERALS[clean]
  if (Object.hasOwn(EN_NUMERALS, clean)) return EN_NUMERALS[clean]
  return null
}

/**
 * Parse explicit response bounds (chars/words/sentences/items) and prior-turn dependency.
 *
 * @param {string} userMessage
 */
export function planResponse(userMessage) {
  const text = typeof userMessage === 'string' ? userMessage.trim() : ''
  const lower = text.toLowerCase()

  /** @type {number | null} */
  let maxChars = null
  /** @type {number | null} */
  let maxWords = null
  /** @type {number | null} */
  let maxSentences = null
  /** @type {number | null} */
  let maxItems = null

  const zhCharsMatch =
    /(?:不超过|最多|控制在|限制在|约|大约|在)?\s*(\d{1,5})\s*(?:个)?字(?:以内|左右|之内)?/.exec(text) ??
    /(\d{1,5})\s*(?:个)?字(?:以内|之内)/.exec(text)
  if (zhCharsMatch) maxChars = parseSmallCount(zhCharsMatch[1])

  const enCharsMatch = /(?:under|within|max(?:imum)?|at most)\s+(\d{1,5})\s*(?:chars?|characters?)\b/i.exec(text)
  if (enCharsMatch && maxChars === null) maxChars = parseSmallCount(enCharsMatch[1])

  const enWordsMatch = /(?:under|within|max(?:imum)?|at most|in)\s+(\d{1,5})\s*words?\b/i.exec(text)
  if (enWordsMatch) maxWords = parseSmallCount(enWordsMatch[1])

  const zhSentenceMatch =
    /(?:不超过|最多|用|限)?\s*(\d{1,3}|[一二两兩三四五六七八九十])\s*句(?:话)?(?:以内|之内|总结|概括|回答)?/.exec(text)
  if (zhSentenceMatch) maxSentences = parseSmallCount(zhSentenceMatch[1])

  const enSentenceMatch =
    /(?:in|within|at most|max(?:imum)?)\s+(\d{1,3}|one|two|three|four|five|six|seven|eight|nine|ten)\s+sentences?\b/i.exec(text)
  if (enSentenceMatch && maxSentences === null) maxSentences = parseSmallCount(enSentenceMatch[1])

  const zhItemsMatch =
    /(?:列举|列出|给出|总结|最多|不超过|只要|分)?\s*(\d{1,3}|[一二两兩三四五六七八九十])\s*(?:条|点|项|个要点|个步骤)/.exec(text)
  if (zhItemsMatch) maxItems = parseSmallCount(zhItemsMatch[1])

  const enItemsMatch =
    /(?:top|list|give|at most|max(?:imum)?)\s+(\d{1,3}|one|two|three|four|five|six|seven|eight|nine|ten)\s+(?:bullet(?:\s+points?)?|points?|items?)\b/i.exec(text)
  if (enItemsMatch && maxItems === null) maxItems = parseSmallCount(enItemsMatch[1])

  const hasStrictBound = maxChars !== null || maxWords !== null || maxSentences !== null || maxItems !== null
  const wantsConcise = /(?:简短|简洁|精简|简明|扼要|briefly|concise|concisely|short answer|tldr)/i.test(text)
  const lengthMode = hasStrictBound ? 'STRICT_BOUNDED' : wantsConcise ? 'CONCISE' : 'DEFAULT'

  /** @type {'NONE' | 'TOPIC' | 'NEW_EXAMPLE' | 'PRIOR_ANSWER' | 'EXACT_QUOTE' | 'EVIDENCE'} */
  let dependency = DEPENDENCY_TYPES.NONE
  if (/(?:原话|原文|逐字|一字不差|复述原话|verbatim|exact\s+quote|exact\s+wording|quote\s+literally)/i.test(text)) {
    dependency = DEPENDENCY_TYPES.EXACT_QUOTE
  } else if (/(?:核查|核验|证据|出处|哪一段|哪一句|时间戳|引用依据|依据哪|fact[\s-]?check|verify\s+(?:the\s+)?claim|evidence\s+source|citation)/i.test(text)) {
    dependency = DEPENDENCY_TYPES.EVIDENCE
  } else if (/(?:换个例子|换一个例子|再举(?:一个|个)?例|换个案例|另一种场景|another\s+example|different\s+example|new\s+example)/i.test(text)) {
    dependency = DEPENDENCY_TYPES.NEW_EXAMPLE
  } else if (/(?:你刚才|上面说的|上一轮|展开讲讲刚才|重写上面|改写刚才|为什么你上面|earlier\s+answer|previous\s+answer|your\s+last\s+(?:answer|reply)|elaborate\s+on\s+(?:that|what\s+you\s+said))/i.test(text)) {
    dependency = DEPENDENCY_TYPES.PRIOR_ANSWER
  } else if (/(?:那它|那这个|它的缺点|它的优点|这个方案|顺便问|接着刚才|继续问|追问|那如果换成|what\s+about\s+its|follow[\s-]?up|in\s+that\s+case|and\s+how\s+does\s+it)/i.test(lower)) {
    dependency = DEPENDENCY_TYPES.TOPIC
  }

  return Object.freeze({
    dependency,
    constraints: Object.freeze({
      max_chars: maxChars,
      max_words: maxWords,
      max_sentences: maxSentences,
      max_items: maxItems,
    }),
    length_mode: lengthMode,
    needs_pinning: dependency === DEPENDENCY_TYPES.EXACT_QUOTE || dependency === DEPENDENCY_TYPES.EVIDENCE,
  })
}

/** @param {string} text */
function firstCoreSentence(text) {
  const normalized = String(text ?? '').replace(/\s+/g, ' ').trim()
  if (!normalized) return ''
  const boundary = /[。！？.!?]/.exec(normalized)
  if (boundary && boundary.index < 180) {
    return normalized.slice(0, boundary.index + 1)
  }
  return normalized.length > 160 ? `${normalized.slice(0, 160)}...` : normalized
}

/** @param {Record<string, unknown>} turn */
function hasAuthorizedEvidence(turn) {
  if (!turn || typeof turn !== 'object') return false
  return (
    turn.pinned === true ||
    turn.role === 'tool' ||
    (Array.isArray(turn.authorized_quotes) && turn.authorized_quotes.length > 0) ||
    (Array.isArray(turn.evidence_segments) && turn.evidence_segments.length > 0)
  )
}

/**
 * Select and prune conversation turns based on the parsed response plan.
 * Never mutates the input history array or its turn objects.
 *
 * @param {Array<Record<string, unknown>>} history
 * @param {ReturnType<typeof planResponse> | string} planOrMessage
 */
export function selectContextTurns(history, planOrMessage) {
  const turns = Array.isArray(history) ? history : []
  const plan = typeof planOrMessage === 'string'
    ? planResponse(planOrMessage)
    : (planOrMessage ?? planResponse(''))
  const dependency = plan.dependency ?? DEPENDENCY_TYPES.NONE

  if (dependency === DEPENDENCY_TYPES.NONE) {
    return Object.freeze({
      mode: 'INDEPENDENT',
      dependency,
      turns: Object.freeze([]),
      pinned_count: 0,
      dropped_turns: turns.length,
    })
  }

  if (dependency === DEPENDENCY_TYPES.TOPIC || dependency === DEPENDENCY_TYPES.NEW_EXAMPLE) {
    const recent = turns.slice(-2)
    const compacted = recent.map(turn => {
      const content = typeof turn.content === 'string' ? turn.content : ''
      const summary = turn.role === 'user'
        ? (typeof turn.topic === 'string' && turn.topic.trim() ? turn.topic.trim() : firstCoreSentence(content))
        : (typeof turn.key_sentence === 'string' && turn.key_sentence.trim()
          ? turn.key_sentence.trim()
          : firstCoreSentence(content))
      return Object.freeze({
        role: String(turn.role ?? 'user'),
        content: summary,
        compacted: true,
        pinned: false,
        ...(turn.turn_id !== undefined ? { turn_id: turn.turn_id } : {}),
      })
    })
    return Object.freeze({
      mode: dependency === DEPENDENCY_TYPES.NEW_EXAMPLE ? 'COMPACT_EXAMPLE' : 'COMPACT_TOPIC',
      dependency,
      turns: Object.freeze(compacted),
      pinned_count: 0,
      dropped_turns: Math.max(0, turns.length - recent.length),
    })
  }

  if (dependency === DEPENDENCY_TYPES.PRIOR_ANSWER) {
    const recent = turns.slice(-2).map(turn => Object.freeze({
      ...turn,
      compacted: false,
      pinned: turn.pinned === true,
    }))
    return Object.freeze({
      mode: 'PRIOR_EXCHANGE',
      dependency,
      turns: Object.freeze(recent),
      pinned_count: recent.filter(item => item.pinned).length,
      dropped_turns: Math.max(0, turns.length - recent.length),
    })
  }

  // EXACT_QUOTE or EVIDENCE: pin all authorized quote/evidence turns and the latest turn verbatim.
  const latestIndex = turns.length - 1
  /** @type {Array<Record<string, unknown>>} */
  const selected = []
  let pinnedCount = 0
  for (let index = 0; index < turns.length; index++) {
    const turn = turns[index]
    const shouldPin = hasAuthorizedEvidence(turn) || index === latestIndex
    if (!shouldPin) continue
    pinnedCount += 1
    selected.push(Object.freeze({
      ...turn,
      compacted: false,
      pinned: true,
    }))
  }

  return Object.freeze({
    mode: 'PINNED_EVIDENCE',
    dependency,
    turns: /** @type {ReadonlyArray<Record<string, unknown>>} */ (Object.freeze(selected)),
    pinned_count: pinnedCount,
    dropped_turns: Math.max(0, turns.length - selected.length),
  })
}

/**
 * Deterministic canonical JSON serializer (sorted object keys) for stable SHA-256 hashing.
 *
 * @param {unknown} value
 * @returns {string}
 */
function canonicalJson(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value)
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`
  const entries = Object.entries(/** @type {Record<string, unknown>} */ (value))
    .filter(([, entryValue]) => entryValue !== undefined)
    .sort(([left], [right]) => (left < right ? -1 : left > right ? 1 : 0))
  return `{${entries.map(([key, entryValue]) => `${JSON.stringify(key)}:${canonicalJson(entryValue)}`).join(',')}}`
}

/** @param {string} text */
function sha256Hex(text) {
  return createHash('sha256').update(text, 'utf8').digest('hex')
}

/**
 * Track model prompt prefix cache stability per lane using SHA-256 fingerprints only.
 * Never retains raw system prompts, tool schemas, or message bodies in memory or output.
 */
export function createPrefixTracker() {
  /**
   * @type {Map<string, {
   *   calls: number,
   *   systemHash: string,
   *   systemBytes: number,
   *   toolsHash: string,
   *   toolsBytes: number,
   *   messages: Array<{ hash: string, bytes: number }>,
   *   lastRatio: number,
   *   lastReason: string,
   * }>}
   */
  const lanes = new Map()

  /**
   * Observe one outbound model call on a lane and compare its prefix with the prior call.
   *
   * @param {{
   *   lane?: string,
   *   system?: unknown,
   *   tools?: unknown,
   *   messages?: Array<unknown>,
   * }} input
   */
  function observe(input = {}) {
    const lane = typeof input.lane === 'string' && input.lane.trim() ? input.lane.trim() : 'default'
    const systemSerialized = typeof input.system === 'string' ? input.system : canonicalJson(input.system ?? '')
    const toolsSerialized = canonicalJson(Array.isArray(input.tools) ? input.tools : [])
    const rawMessages = Array.isArray(input.messages) ? input.messages : []

    const systemHash = sha256Hex(systemSerialized)
    const systemBytes = Buffer.byteLength(systemSerialized, 'utf8')
    const toolsHash = sha256Hex(toolsSerialized)
    const toolsBytes = Buffer.byteLength(toolsSerialized, 'utf8')
    const messageDigests = rawMessages.map(msg => {
      const serialized = canonicalJson(msg)
      return {
        hash: sha256Hex(serialized),
        bytes: Buffer.byteLength(serialized, 'utf8'),
      }
    })

    const totalMessageBytes = messageDigests.reduce((sum, item) => sum + item.bytes, 0)
    const totalContentBytes = systemBytes + toolsBytes + totalMessageBytes
    const stablePrefixHash = sha256Hex(`${systemHash}|${toolsHash}`)
    const stablePrefixBytes = systemBytes + toolsBytes
    const prefixFingerprint = sha256Hex(
      `${systemHash}|${toolsHash}|${messageDigests.map(item => item.hash).join('|')}`,
    )

    const previous = lanes.get(lane)
    const callIndex = (previous?.calls ?? 0) + 1

    let commonMessageCount = 0
    let commonContentBytes = 0
    /** @type {string | null} */
    let firstChangedSegment = null
    /** @type {string} */
    let changeReason = PREFIX_CHANGE_REASONS.FIRST_CALL

    if (previous) {
      if (previous.systemHash !== systemHash) {
        changeReason = PREFIX_CHANGE_REASONS.SYSTEM_CHANGE
        firstChangedSegment = 'system'
        commonMessageCount = 0
        commonContentBytes = 0
      } else if (previous.toolsHash !== toolsHash) {
        changeReason = PREFIX_CHANGE_REASONS.TOOL_CHANGE
        firstChangedSegment = 'tools'
        commonMessageCount = 0
        commonContentBytes = systemBytes
      } else {
        commonContentBytes = systemBytes + toolsBytes
        const limit = Math.min(previous.messages.length, messageDigests.length)
        while (commonMessageCount < limit && previous.messages[commonMessageCount].hash === messageDigests[commonMessageCount].hash) {
          commonContentBytes += messageDigests[commonMessageCount].bytes
          commonMessageCount += 1
        }
        if (commonMessageCount === previous.messages.length && messageDigests.length >= previous.messages.length) {
          changeReason = PREFIX_CHANGE_REASONS.APPEND
          firstChangedSegment = messageDigests.length > previous.messages.length ? `messages[${commonMessageCount}]` : null
        } else {
          changeReason = PREFIX_CHANGE_REASONS.MESSAGE_CHANGE
          firstChangedSegment = `messages[${commonMessageCount}]`
        }
      }
    }

    const prefixHitRatio = totalContentBytes > 0
      ? Number((commonContentBytes / totalContentBytes).toFixed(4))
      : (previous ? 1 : 0)

    lanes.set(lane, {
      calls: callIndex,
      systemHash,
      systemBytes,
      toolsHash,
      toolsBytes,
      messages: messageDigests,
      lastRatio: prefixHitRatio,
      lastReason: changeReason,
    })

    return Object.freeze({
      lane,
      call_index: callIndex,
      common_message_count: commonMessageCount,
      common_content_bytes: commonContentBytes,
      total_content_bytes: totalContentBytes,
      prefix_hit_ratio: prefixHitRatio,
      first_changed_segment: firstChangedSegment,
      change_reason: changeReason,
      prefix_fingerprint: prefixFingerprint,
      stable_prefix_hash: stablePrefixHash,
      stable_prefix_bytes: stablePrefixBytes,
      dynamic_tail_bytes: totalMessageBytes,
      prefix_change_reason: changeReason,
    })
  }

  function snapshot() {
    /** @type {Record<string, unknown>} */
    const summary = {}
    for (const [lane, state] of lanes.entries()) {
      summary[lane] = Object.freeze({
        calls: state.calls,
        message_count: state.messages.length,
        system_hash: state.systemHash,
        tools_hash: state.toolsHash,
        last_prefix_hit_ratio: state.lastRatio,
        last_change_reason: state.lastReason,
      })
    }
    return Object.freeze({ lanes: Object.freeze(summary) })
  }

  return Object.freeze({
    observe,
    record: observe,
    snapshot,
  })
}
