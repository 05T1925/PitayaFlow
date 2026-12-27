/** Execution limits are server-owned. This validator also guards the plugin's environment boundary. */
export function validReviewExecution(value) {
  return value?.version === 'review-execution-1' && value.request_scope === 'agent/request' &&
    ['max_model_requests', 'max_tool_calls', 'output_limit_bytes', 'deadline_ms'].every(key =>
      Number.isSafeInteger(value[key]) && value[key] > 0 && value[key] <= 2_147_483_647)
}

/**
 * PF-LV-13: any signed execution policy a protocol-bound scenario can carry. The review policy is
 * accepted exactly as validReviewExecution accepts it; the video-qa policy additionally carries the
 * query budget and the output token ceiling (VideoQaExecutionPolicy.java writes the same fields).
 */
export function validExecutionPolicy(value) {
  if (value?.version === 'review-execution-1') return validReviewExecution(value)
  return value?.version === 'video-qa-execution-1' && value.request_scope === 'agent/request' &&
    ['max_model_requests', 'max_tool_calls', 'max_query_calls', 'output_limit_bytes', 'max_output_tokens', 'deadline_ms'].every(key =>
      Number.isSafeInteger(value[key]) && value[key] > 0 && value[key] <= 2_147_483_647)
}

/** A successful draft cannot repair a rejected or unaudited execution. */
export function executionProblem(result, limits) {
  if (result.output_bytes > limits.output_limit_bytes) return 'output_limit'
  const audit = result.request_audit
  if (!audit || audit.version !== limits.version || audit.mounted !== true ||
      audit.limit !== limits.max_model_requests || !Number.isSafeInteger(audit.admitted) || audit.admitted < 1 ||
      !Number.isSafeInteger(audit.denied) || audit.denied < 0 ||
      !Number.isSafeInteger(result.tool_calls) || result.tool_calls < 1 ||
      !Number.isSafeInteger(result.output_bytes) || result.output_bytes < 0) return 'execution_audit_missing'
  if (audit.denied > 0 || audit.admitted > limits.max_model_requests) return audit.reason || 'model_call_limit'
  if (result.tool_calls > limits.max_tool_calls) return 'tool_call_limit'
  if (result.tool_results?.some(item => item.text?.includes('PF_TOOL_CALL_LIMIT'))) return 'tool_call_limit'
  if (result.terminal_error) return 'execution_failed'
  return null
}
