/* ===================================================================
 * 成品油调价周期核心算法（纯模块，无 DOM 依赖，可直接做单元测试）
 *
 * 发改委《石油价格管理办法》规则：
 *   1. 每 10 个中国法定「工作日」为一个计价周期，第 10 个工作日 24 时生效；
 *   2. 周一至周五且非法定放假调休日为工作日；
 *   3. 国家规定的周末调休补班日计入工作日；
 *   4. 即使某周期因涨跌幅不足 50 元/吨发生「搁浅」（本次不调价，未调金额
 *      纳入下次累加或冲抵），调价窗口依然按 10 个工作日照常推进，不会后移。
 *
 * 数据来源双保险：
 *   - 优先采用后端从数据源页面直接解析的权威调价日期（合法且未过期时）；
 *   - 页面未给出或已过期（如调价次日凌晨页面尚未更新）时，无缝回退到基于
 *     按年合并的真实节假日表进行的 10 个工作日严格推算。
 * =================================================================== */

export const SEED_ANCHOR = "2026-12-24";
export const CYCLE_WORKDAYS = 10;
const MAX_SERVER_ADJUST_DAYS = 45;

/** 本地日期格式化为 YYYY-MM-DD（禁止用 toISOString，避免 UTC+8 凌晨跨天错位） */
export function ymd(d) {
  const p = (n) => String(n).padStart(2, "0");
  return d.getFullYear() + "-" + p(d.getMonth() + 1) + "-" + p(d.getDate());
}

/** 解析 YYYY-MM-DD 为本地零点 Date；格式或日历非法时返回 null */
export function parseYmd(s) {
  if (typeof s !== "string") return null;
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(s.trim());
  if (!m) return null;
  const y = Number(m[1]);
  const mo = Number(m[2]);
  const day = Number(m[3]);
  const d = new Date(y, mo - 1, day);
  if (
    d.getFullYear() !== y ||
    d.getMonth() !== mo - 1 ||
    d.getDate() !== day
  ) {
    return null;
  }
  return d;
}

/** 距目标日期还有几天（按本地自然日计算，0 表示就是今天，负数表示已过期） */
export function daysUntil(date, now) {
  const a = new Date(date.getFullYear(), date.getMonth(), date.getDate());
  const b0 = now || new Date();
  const b = new Date(b0.getFullYear(), b0.getMonth(), b0.getDate());
  return Math.round((a.getTime() - b.getTime()) / 86400000);
}

/** 创建空的跨年节假日表 */
export function createHolidayTable() {
  return {
    off: new Set(),
    makeup: new Set(),
    years: new Set(),
  };
}

/**
 * 把某一年的节假日数据累加合并进表（绝不覆盖其他年份！）。
 * 旧实现在 11~12 月拉取次年节假日时会整表覆盖当年，导致当年数据丢失。
 */
export function mergeHolidayYear(table, data) {
  if (!table || !data || !Array.isArray(data.off) || data.off.length === 0) {
    return false;
  }
  const year = Number(data.year);
  if (!Number.isInteger(year)) return false;

  for (const d of data.off) {
    if (typeof d === "string" && d) table.off.add(d);
  }
  for (const d of data.makeup || []) {
    if (typeof d === "string" && d) table.makeup.add(d);
  }
  table.years.add(year);
  return true;
}

/** 序列化节假日表以便落盘到 localStorage */
export function serializeHolidayTable(table) {
  return {
    off: Array.from(table.off),
    makeup: Array.from(table.makeup),
    years: Array.from(table.years).sort((a, b) => a - b),
    savedAt: Date.now(),
  };
}

/** 从持久化对象恢复节假日表 */
export function restoreHolidayTable(raw) {
  const table = createHolidayTable();
  if (!raw || !Array.isArray(raw.years)) return table;
  for (const y of raw.years) {
    if (Number.isInteger(y)) table.years.add(y);
  }
  for (const d of raw.off || []) {
    if (typeof d === "string") table.off.add(d);
  }
  for (const d of raw.makeup || []) {
    if (typeof d === "string") table.makeup.add(d);
  }
  return table;
}

/** 某天是否为中国法定工作日（周末调休补班算工作日，法定放假调休不算） */
export function isWorkday(d, table) {
  const s = ymd(d);
  if (table && table.makeup && table.makeup.has(s)) return true;
  if (table && table.off && table.off.has(s)) return false;
  const w = d.getDay();
  return w !== 0 && w !== 6;
}

/** 从 start 起往后数 n 个工作日，返回那一天的 Date */
export function addWorkdays(start, n, table) {
  const d = new Date(start.getFullYear(), start.getMonth(), start.getDate());
  let count = 0;
  let guard = 0;
  while (count < n && guard < 400) {
    d.setDate(d.getDate() + 1);
    guard++;
    if (isWorkday(d, table)) count++;
  }
  return d;
}

/**
 * 计算从 anchor 推进到 now 及其跨年周期所需加载的全部年份。
 * 例如 anchor 在 2025 年、当前在 2026 年底，必须覆盖 2025、2026、2027，
 * 避免缺失中间年份节假日导致周期累计偏移。
 */
export function requiredHolidayYears(now, anchor) {
  const base = now || new Date();
  const curY = base.getFullYear();
  const anchorDate = parseYmd(anchor || SEED_ANCHOR);
  const startY = anchorDate
    ? Math.max(curY - 3, Math.min(curY, anchorDate.getFullYear()))
    : curY;
  const years = [];
  for (let y = startY; y <= curY + 1; y++) {
    years.push(y);
  }
  return years;
}

/**
 * 在锚点之后连续按 10 个工作日推进，找到「今天及以后」的第一个调价日。
 * （即使锚点在今天之后，也直接返回锚点本身，兼容新近确认的官方日期。）
 */
export function nextAdjustDate(now, anchor, table) {
  const base = now || new Date();
  const today = new Date(base.getFullYear(), base.getMonth(), base.getDate());
  let cursor = parseYmd(anchor || SEED_ANCHOR) || parseYmd(SEED_ANCHOR);

  if (cursor.getTime() >= today.getTime()) {
    return cursor;
  }

  let guard = 0;
  while (guard < 400) {
    const next = addWorkdays(cursor, CYCLE_WORKDAYS, table);
    if (next.getTime() >= today.getTime()) return next;
    cursor = next;
    guard++;
  }
  return addWorkdays(cursor, CYCLE_WORKDAYS, table);
}

/**
 * 找出落在 (from, to] 区间内的最后一个调价周期点（用于平滑推进本地锚点）。
 */
export function lastCycleWithin(from, to, anchor, table) {
  let cursor = parseYmd(anchor || SEED_ANCHOR) || parseYmd(SEED_ANCHOR);
  let found = null;
  let guard = 0;
  while (guard < 500) {
    const next = addWorkdays(cursor, CYCLE_WORKDAYS, table);
    if (next.getTime() > to.getTime()) break;
    if (next.getTime() > from.getTime()) {
      found = next;
    }
    cursor = next;
    guard++;
  }
  return found;
}

/** 校验后端从页面解析出的调价日期是否有效（合法且未过期且不超过 45 天） */
export function parseValidServerAdjust(serverAdjust, now) {
  const d = parseYmd(serverAdjust);
  if (!d) return null;
  const days = daysUntil(d, now);
  if (days < 0 || days > MAX_SERVER_ADJUST_DAYS) return null;
  return d;
}

/**
 * 综合计算下次调价信息：
 *   1. 页面直出权威日期有效时直接采用（reliable=true, source="server"）；
 *   2. 否则用本地 10 工作日周期推算，要求推进路径经过的全部年份均已加载节假日。
 */
export function resolveAdjustInfo({ now, anchor, table, serverAdjust } = {}) {
  const base = now || new Date();
  const validServer = parseValidServerAdjust(serverAdjust, base);
  if (validServer) {
    return {
      date: validServer,
      ymd: ymd(validServer),
      days: daysUntil(validServer, base),
      reliable: true,
      source: "server",
    };
  }

  const effectiveAnchor = parseYmd(anchor) ? anchor : SEED_ANCHOR;
  const anchorDate = parseYmd(effectiveAnchor);
  const d = nextAdjustDate(base, effectiveAnchor, table);

  const minY = Math.min(anchorDate.getFullYear(), base.getFullYear());
  const maxY = d.getFullYear();
  let reliable = !!(table && table.years && table.years.size > 0);
  if (reliable) {
    for (let y = minY; y <= maxY; y++) {
      if (!table.years.has(y)) {
        reliable = false;
        break;
      }
    }
  }

  return {
    date: d,
    ymd: ymd(d),
    days: daysUntil(d, base),
    reliable,
    source: "calc",
  };
}

/**
 * 生成桌面小组件右上角的精简倒计时文案。
 * 可靠时：调价 1/8 · 14天 / 调价 明日24时 / 调价 今日24时
 * 不可靠时回退最近更新时间：更新 HH:MM
 */
export function formatWidgetAdjustText(info, fallbackUpdatedAt) {
  if (info && info.reliable && info.date && info.days >= 0) {
    const d = info.date;
    const md = d.getMonth() + 1 + "/" + d.getDate();
    if (info.days > 1) return "调价 " + md + " · " + info.days + "天";
    if (info.days === 1) return "调价 明日24时";
    return "调价 今日24时";
  }
  if (!fallbackUpdatedAt) return "";
  const dt = new Date(fallbackUpdatedAt * 1000);
  const hh = String(dt.getHours()).padStart(2, "0");
  const mm = String(dt.getMinutes()).padStart(2, "0");
  return "更新 " + hh + ":" + mm;
}
