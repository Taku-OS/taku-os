import type {Language} from '../i18n';

/**
 * Taku's own task messages in the user's language (BUG-0057). The broker writes each one as
 * English `message` text, which the Agent and CLI read, plus a stable `messageCode`. A message
 * without a known code (a model's own task result, or an older broker) is shown as written.
 */
const MESSAGES: Record<string, [string, string]> = {
  TURN_FAILED: ['This turn failed. Please retry.', '本轮请求失败，请重试。'],
  TURN_TIMED_OUT: ['Execution timed out. Check the results of any actions.', '执行超时，请检查已执行操作的结果。'],
  TURN_STOPPED: ['Stopped. Completed actions will not be automatically undone.', '已停止。已完成的操作不会自动撤销。'],
  STOP_UNCONFIRMED: ['The conversation was interrupted, but the underlying process has not confirmed stopping. Check the results of any actions.',
    '对话已中断，但底层进程尚未确认停止，请检查已执行操作的结果。'],
  TURN_ENDED: ['This turn has ended. See the reply for the actual results.', '本轮已结束，实际结果请查看回复。'],
  BROKER_RESTARTED: ['The background service restarted without confirming this turn completed. Check any actions already taken before resubmitting.',
    '后台服务已重启，未能确认本轮是否完成。重新提交前，请检查已执行的操作。'],
  BACKGROUND_FAILED: ['Background execution failed. Check the results before retrying.', '后台执行失败，请先检查结果再重试。'],
  AGY_SIGN_IN_REQUIRED: ['Sign in to agy with Google in Settings, then try again.', '请在设置中使用 Google 账号登录 agy 后重试。'],
  AGY_MODEL_UNAVAILABLE: ['This agy model is no longer available. Refresh your models and choose another one.', '此 agy 模型已下线，请刷新模型列表并重新选择。'],
  AGY_MODEL_LIST_UNAVAILABLE: ['agy could not list available models. Refresh your account in Settings.', '无法获取 agy 可用模型，请在设置中刷新账号状态。'],
  AGY_MODEL_FORBIDDEN: ['Your Google account cannot use this agy model. Choose another one.', '当前 Google 账号无权使用此 agy 模型，请选择其他模型。'],
  AGY_QUOTA_EXCEEDED: ['Your agy quota is exhausted. Check usage or try again later.', 'agy 额度已用完，请检查用量或稍后重试。'],
  AGY_SESSION_UNSUPPORTED: ['This version of agy cannot restore the conversation. Check for an update.', '此版本的 agy 无法恢复对话，请检查更新。'],
  AGY_MCP_UNSUPPORTED: ['This version of agy cannot connect to phone tools. Check for an update.', '此版本的 agy 无法连接手机工具，请检查更新。'],
  AGY_UNAVAILABLE: ['agy is unavailable. Check your connection and review any actions before retrying.', 'agy 暂不可用，请检查网络并核对已执行的操作后再重试。'],
  RUNTIME_NOT_INSTALLED: ['This conversation’s agent runtime is not installed. Install it in Settings, or start a new task with an installed default runtime.',
    '此对话使用的运行时未安装。请前往设置安装，或用已安装的默认运行时新建任务。'],
  RUNTIME_NOT_FOUND: ['This conversation’s agent runtime was removed. Start a new task with the default runtime.', '此对话使用的运行时已移除，请用默认运行时新建任务。'],
  RUNTIME_UNAVAILABLE: ['This conversation’s agent runtime is unavailable. The task did not run. Please retry later.', '此对话使用的运行时暂不可用，任务未执行，请稍后重试。'],
  NETWORK_FAILED: ['Assistant network connection failed. Check the phone network and local proxy.', '助手网络连接失败，请检查手机网络和本地代理。'],
  IMAGE_MODEL_REQUIRED: ['The current model does not support images. Select a model that supports images, or remove images and screenshots before sending.',
    '当前模型不支持图片。请选择支持图片的模型，或移除图片和截图后再发送。'],
  IMAGE_CAPABILITY_UNKNOWN: ['Cannot confirm the current model’s image capability. Refresh the model catalog and retry.',
    '无法确认当前模型是否支持图片，请刷新模型列表后重试。'],
  CANCELLED_BEFORE_START: ['Cancelled before execution.', '已在开始执行前取消。'],
  WORKING: ['Taku is working. You can continue using your phone.', 'Taku 正在处理，你可以继续使用手机。'],
  STOPPING: ['Stopping. Completed actions will not be automatically undone.', '正在停止。已完成的操作不会自动撤销。'],
  PREPARING_SCREEN: ['Preparing the independent execution screen…', '正在准备独立执行屏幕…'],
  NO_ACCOUNT: ['This device has no connected account. Connect an account to start a conversation; your message draft remains on the phone.',
    '此设备尚未连接账号。连接账号后即可开始对话，消息草稿仍保留在手机上。'],
  RECORD_DAMAGED: ['The local task record is damaged. It was preserved and this turn was stopped. Check the results before resubmitting.',
    '本地任务记录已损坏，已保留原记录并停止本轮。重新提交前请检查结果。'],
};

export const RUNTIME_START_FAILURES: ReadonlySet<string> = new Set([
  'RUNTIME_NOT_INSTALLED', 'RUNTIME_NOT_FOUND', 'RUNTIME_UNAVAILABLE',
  'AGY_SIGN_IN_REQUIRED', 'AGY_MODEL_UNAVAILABLE', 'AGY_MODEL_LIST_UNAVAILABLE', 'AGY_MODEL_FORBIDDEN',
  'AGY_QUOTA_EXCEEDED', 'AGY_SESSION_UNSUPPORTED', 'AGY_MCP_UNSUPPORTED', 'AGY_UNAVAILABLE',
]);

/** The task ended before its prompt was sent (the broker's `RuntimeStartFailure`), so no reply will ever come. */
export const isRuntimeStartFailure = (code: string | undefined) => Boolean(code && RUNTIME_START_FAILURES.has(code));

const TURN_FAILURE_MESSAGES: Record<string, [string, string]> = {
  TURN_USAGE_LIMIT: ['The model usage limit has been reached.', '已达到模型使用额度上限。'],
  TURN_SESSION_BUDGET: ['The current session budget has been reached.', '已达到当前会话的预算上限。'],
  TURN_RATE_LIMIT: ['The model service is limiting requests.', '模型服务正在限制请求频率。'],
  TURN_OVERLOADED: ['The model service is overloaded.', '模型服务负载过高。'],
  TURN_SERVER_ERROR: ['The model service returned a server error.', '模型服务返回了服务器错误。'],
  TURN_UNAUTHORIZED: ['The model service rejected authentication.', '模型服务未通过身份验证。'],
  TURN_FORBIDDEN: ['The model service denied access.', '模型服务拒绝访问。'],
  TURN_BAD_REQUEST: ['The model service rejected the request.', '模型服务拒绝了本次请求。'],
  TURN_CONTEXT_LIMIT: ['The conversation exceeds the model context window.', '会话超出模型上下文长度。'],
  TURN_HTTP_FAILED: ['The model HTTP request failed.', '模型的 HTTP 请求失败。'],
  TURN_STREAM_FAILED: ['The model response stream could not connect.', '无法连接模型响应流。'],
  TURN_DISCONNECTED: ['The model response stream disconnected before completion.', '模型响应流在完成前断开。'],
  TURN_ATTEMPTS_EXHAUSTED: ['The model request exhausted its attempts.', '模型请求已达到尝试次数上限。'],
};

export function runtimeFailureMessage(language: Language, code: string | undefined): string | undefined {
  if (code?.startsWith('AGY_') && RUNTIME_START_FAILURES.has(code)) return MESSAGES[code][language === 'zh' ? 1 : 0];
  return code && Object.hasOwn(TURN_FAILURE_MESSAGES, code)
    ? TURN_FAILURE_MESSAGES[code][language === 'zh' ? 1 : 0]
    : undefined;
}

/** Notes the broker appends after a message (`messageNotes`), in the order written. */
const NOTES: Record<string, [string, string]> = {
  HISTORY_UNSYNCED: ['History has not fully synchronized. Reopen the conversation to refresh.', '会话记录尚未完全同步，请重新打开会话以刷新。'],
  HARNESS_INCOMPLETE: ['Some Harness receipts have not been saved; native execution results are unchanged.', '部分 Harness 回执尚未保存，原生执行结果不受影响。'],
};

export function taskMessage(language: Language, code: string | undefined, message: string, notes: readonly string[] = []): string {
  const index = language === 'zh' ? 1 : 0;
  const known = runtimeFailureMessage(language, code) ?? (code && Object.hasOwn(MESSAGES, code) ? MESSAGES[code][index] : undefined);
  // An unknown code or note (a newer broker) shows the broker's own text rather than part of it.
  if (!known || notes.some(note => !NOTES[note])) return message;
  return [known, ...notes.map(note => NOTES[note][index])].join(index ? '' : ' ');
}
