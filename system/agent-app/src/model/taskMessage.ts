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
  NETWORK_FAILED: ['Assistant network connection failed. Check the phone network and local proxy.', '助手网络连接失败，请检查手机网络和本地代理。'],
  IMAGE_MODEL_REQUIRED: ['The current model does not support images. Select a model that supports images, or remove images and screenshots before sending.',
    '当前模型不支持图片。请选择支持图片的模型，或移除图片和截图后再发送。'],
  IMAGE_CAPABILITY_UNKNOWN: ['Cannot confirm the current model’s image capability. Refresh the model catalog and retry.',
    '无法确认当前模型是否支持图片，请刷新模型列表后重试。'],
  CANCELLED_BEFORE_START: ['Cancelled before execution.', '已在开始执行前取消。'],
  WORKING: ['Taku is working. You can continue using your phone.', 'Taku 正在处理，你可以继续使用手机。'],
  STOPPING: ['Stopping. Completed actions will not be automatically undone.', '正在停止。已完成的操作不会自动撤销。'],
  PREPARING_SCREEN: ['Preparing the independent execution screen…', '正在准备独立执行屏幕…'],
};

const HISTORY_UNSYNCED: [string, string] = ['History has not fully synchronized. Reopen the conversation to refresh.', '会话记录尚未完全同步，请重新打开会话以刷新。'];

export function taskMessage(language: Language, code: string | undefined, message: string, historyUnsynced = false): string {
  const known = code ? MESSAGES[code] : undefined;
  if (!known) return message;
  const index = language === 'zh' ? 1 : 0;
  return historyUnsynced ? `${known[index]}${index ? '' : ' '}${HISTORY_UNSYNCED[index]}` : known[index];
}
