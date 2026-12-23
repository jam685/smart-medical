/**
 * 数字医生小林回复中的“功能入口”词典与分段器。
 *
 * 设计目的：
 * 1. 模型只输出纯文本，不输出 URL / Markdown 链接，避免模型编造错误地址；
 * 2. 前端按固定词典把入口名称加粗并渲染为可点击链接；
 * 3. 最长优先匹配，避免“我的挂号”被拆成“我的”+“挂号”；
 * 4. 业务状态词（挂号成功/挂号单号/挂号费/挂号记录/挂号状态/挂号号源）不拆成挂号入口。
 *
 * 该文件只负责纯文本分段，不依赖 Vue / 路由，便于单元测试。
 */

/** 入口名称 → 患者端路由（与患者侧边栏/页面入口保持一致） */
export const ENTRY_LINKS = [
  { label: '智能预问诊', route: '/patient/ai-chat' },
  { label: '预约挂号', route: '/patient/appointments/create' },
  { label: '我的挂号', route: '/patient/appointments' },
  { label: '挂号', route: '/patient/appointments' },
  { label: '在线问诊', route: '/patient/online-consults' },
  { label: '发起问诊', route: '/patient/online-consults/create' },
  { label: '就诊进度', route: '/patient/visits' },
  { label: '我的报告', route: '/patient/reports' },
  { label: '处方报告', route: '/patient/reports?tab=prescription' },
  { label: '检查报告', route: '/patient/reports?tab=physical' },
  { label: '体检报告', route: '/patient/reports?tab=physical' },
];

/** 挂号相关业务状态词：这些词里的“挂号”不当作入口链接 */
const APPOINT_STATUS_SUFFIX = '成功|单号|单|费用|费|记录|状态|号源';

const ROUTE_BY_LABEL = new Map(ENTRY_LINKS.map((item) => [item.label, item.route]));

/** 按词典最长优先构造匹配正则（挂号单独排除业务状态词） */
const ENTRY_REGEXP = new RegExp(
  '('
    + [...ENTRY_LINKS]
        .sort((a, b) => b.label.length - a.label.length)
        .map((item) => item.label === '挂号' ? '挂号(?!' + APPOINT_STATUS_SUFFIX + ')' : item.label)
        .join('|')
    + ')',
  'g',
);

/**
 * 将一段小林回复拆成“普通文本 / 可点击入口”片段。
 * 未命中词典的文本原样返回；命中入口的片段带 route。
 *
 * @param {string} text 小林回复原文
 * @returns {{ text: string, route?: string }[]} 片段数组
 */
export function splitEntryLinks(text) {
  const src = typeof text === 'string' ? text : '';
  if (!src) return [];
  const segments = [];
  let lastIndex = 0;
  let match;
  ENTRY_REGEXP.lastIndex = 0;
  while ((match = ENTRY_REGEXP.exec(src)) !== null) {
    if (!match[0]) {
      ENTRY_REGEXP.lastIndex += 1;
      continue;
    }
    if (match.index > lastIndex) {
      segments.push({ text: src.slice(lastIndex, match.index) });
    }
    const label = match[0];
    segments.push({ text: label, route: ROUTE_BY_LABEL.get(label) });
    lastIndex = match.index + label.length;
  }
  if (lastIndex < src.length) {
    segments.push({ text: src.slice(lastIndex) });
  }
  return segments;
}
