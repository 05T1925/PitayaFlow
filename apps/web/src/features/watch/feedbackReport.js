import {apiRequest} from '../shared/apiClient.js';

export async function downloadFeedbackReport(report, token) {
  if (!token || !report?.video_id || !report?.report_id || report.status !== 'READY') {
    throw new Error('请先生成当前作品的反馈报告。');
  }
  const path = '/videos/' + encodeURIComponent(report.video_id)
    + '/watch/feedback-report/export.html?reportId=' + encodeURIComponent(report.report_id);
  const response = await apiRequest(path, {token});
  const url = URL.createObjectURL(await response.blob());
  try {
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = 'feedback-' + report.video_id + '-v' + report.source_version + '.html';
    anchor.click();
  } finally {
    URL.revokeObjectURL(url);
  }
}
