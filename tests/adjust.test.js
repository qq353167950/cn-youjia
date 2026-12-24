import test from "node:test";
import assert from "node:assert/strict";
import {
  SEED_ANCHOR,
  ymd,
  parseYmd,
  daysUntil,
  createHolidayTable,
  mergeHolidayYear,
  serializeHolidayTable,
  restoreHolidayTable,
  isWorkday,
  addWorkdays,
  nextAdjustDate,
  requiredHolidayYears,
  parseValidServerAdjust,
  resolveAdjustInfo,
  formatWidgetAdjustText,
} from "../src/adjust.js";

/** 2025~2027 真实法定放假与调休补班样例（来自 timor.tech / 国务院办公厅放假安排） */
const HOLIDAY_2025 = {
  year: 2025,
  off: ["2025-01-01", "2025-10-01", "2025-10-02", "2025-10-03", "2025-10-04", "2025-10-05", "2025-10-06", "2025-10-07", "2025-10-08"],
  makeup: ["2025-09-28", "2025-10-11"],
};

const HOLIDAY_2026 = {
  year: 2026,
  off: [
    "2026-01-01", "2026-01-02", "2026-01-03",
    "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18",
    "2026-02-19", "2026-02-20", "2026-02-21", "2026-02-22", "2026-02-23",
    "2026-04-04", "2026-04-05", "2026-04-06",
    "2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05",
    "2026-06-19", "2026-06-20", "2026-06-21",
    "2026-09-25", "2026-09-26", "2026-09-27",
    "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04",
    "2026-10-05", "2026-10-06", "2026-10-07",
  ],
  makeup: [
    "2026-01-04",
    "2026-02-14",
    "2026-02-28",
    "2026-05-09",
    "2026-09-20",
    "2026-10-10",
  ],
};

const HOLIDAY_2027 = {
  year: 2027,
  off: ["2027-01-01", "2027-01-02", "2027-01-03"],
  makeup: ["2027-01-31"],
};

function makeFullTable() {
  const t = createHolidayTable();
  mergeHolidayYear(t, HOLIDAY_2025);
  mergeHolidayYear(t, HOLIDAY_2026);
  mergeHolidayYear(t, HOLIDAY_2027);
  return t;
}

test("跨年合并节假日表不会覆盖已有年份，并支持序列化恢复", () => {
  const t = createHolidayTable();
  assert.equal(mergeHolidayYear(t, HOLIDAY_2026), true);
  assert.equal(mergeHolidayYear(t, HOLIDAY_2027), true);

  assert.equal(t.years.has(2026), true);
  assert.equal(t.years.has(2027), true);
  assert.equal(t.off.has("2026-01-01"), true);
  assert.equal(t.off.has("2027-01-01"), true);
  assert.equal(t.makeup.has("2026-01-04"), true);

  const restored = restoreHolidayTable(serializeHolidayTable(t));
  assert.equal(restored.years.has(2026), true);
  assert.equal(restored.years.has(2027), true);
  assert.equal(restored.makeup.has("2026-02-14"), true);
});

test("工作日判定：法定假不计入、周末调休补班计入", () => {
  const t = makeFullTable();
  assert.equal(isWorkday(parseYmd("2026-01-01"), t), false); // 周四元旦放假
  assert.equal(isWorkday(parseYmd("2026-01-04"), t), true);  // 周日元旦补班
  assert.equal(isWorkday(parseYmd("2026-02-14"), t), true);  // 周六春节前补班
  assert.equal(isWorkday(parseYmd("2026-02-16"), t), false); // 周一除夕放假
  assert.equal(isWorkday(parseYmd("2026-12-24"), t), true);  // 普通周四
  assert.equal(isWorkday(parseYmd("2026-12-26"), t), false); // 普通周六
});

test("按发改委 10 工作日规则从 2025-11-24 全年推进，精确命中 2026 与 2027 真实调价日", () => {
  const t = makeFullTable();
  const expectedMilestones = [
    "2025-12-08",
    "2025-12-22",
    "2026-01-06", // 含元旦放假与 1/4 补班
    "2026-01-20",
    "2026-02-03",
    "2026-02-24", // 含 2/14 补班与春节长假
    "2026-03-09", // 含 2/28 补班
  ];

  let cur = parseYmd("2025-11-24");
  for (const exp of expectedMilestones) {
    cur = addWorkdays(cur, 10, t);
    assert.equal(ymd(cur), exp);
  }

  // 验证 2026 年底关键节点
  assert.equal(ymd(nextAdjustDate(parseYmd("2026-11-20"), "2025-11-24", t)), "2026-11-26");
  assert.equal(ymd(nextAdjustDate(parseYmd("2026-12-01"), "2025-11-24", t)), "2026-12-10");
  assert.equal(ymd(nextAdjustDate(parseYmd("2026-12-24"), "2025-11-24", t)), "2026-12-24");
  // 跨过 12-24 24时 进入 12-25 后，应精准推进到 2027-01-08（跳过元旦 1/1~1/3）
  assert.equal(ymd(nextAdjustDate(parseYmd("2026-12-25"), "2025-11-24", t)), "2027-01-08");
});

test("resolveAdjustInfo：优先页面权威日期，过期自动回退算法推算", () => {
  const t = makeFullTable();

  // 1) 当天（2026-12-24）页面给出 2026-12-24：有效，显示今日 24 时（days=0）
  const onDay = resolveAdjustInfo({
    now: new Date(2026, 11, 24, 15, 0, 0),
    anchor: SEED_ANCHOR,
    table: t,
    serverAdjust: "2026-12-24",
  });
  assert.equal(onDay.reliable, true);
  assert.equal(onDay.source, "server");
  assert.equal(onDay.ymd, "2026-12-24");
  assert.equal(onDay.days, 0);

  // 2) 次日凌晨（2026-12-25）页面尚未刷新仍显示 2026-12-24：应判定过期并自动推算 2027-01-08
  const nextMorning = resolveAdjustInfo({
    now: new Date(2026, 11, 25, 0, 30, 0),
    anchor: SEED_ANCHOR,
    table: t,
    serverAdjust: "2026-12-24",
  });
  assert.equal(nextMorning.reliable, true);
  assert.equal(nextMorning.source, "calc");
  assert.equal(nextMorning.ymd, "2027-01-08");
  assert.equal(nextMorning.days, 14);

  // 3) 缺少 2027 年节假日数据时，跨年推算应标记 reliable=false，不误报精确值
  const only2026 = createHolidayTable();
  mergeHolidayYear(only2026, HOLIDAY_2026);
  const crossWithout2027 = resolveAdjustInfo({
    now: new Date(2026, 11, 25, 9, 0, 0),
    anchor: "2026-12-24",
    table: only2026,
    serverAdjust: null,
  });
  assert.equal(crossWithout2027.reliable, false);
});

test("requiredHolidayYears 覆盖从锚点年到次年的所有年份", () => {
  assert.deepEqual(
    requiredHolidayYears(new Date(2026, 11, 25), "2025-11-24"),
    [2025, 2026, 2027]
  );
  assert.deepEqual(
    requiredHolidayYears(new Date(2026, 11, 25), "2026-12-24"),
    [2026, 2027]
  );
});

test("小组件倒计时文案格式化与兜底", () => {
  const mk = (ymdStr, days, reliable = true) => ({
    date: parseYmd(ymdStr),
    ymd: ymdStr,
    days,
    reliable,
  });
  assert.equal(formatWidgetAdjustText(mk("2027-01-08", 14), 0), "调价 1/8 · 14天");
  assert.equal(formatWidgetAdjustText(mk("2026-12-24", 1), 0), "调价 明日24时");
  assert.equal(formatWidgetAdjustText(mk("2026-12-24", 0), 0), "调价 今日24时");

  const ts = Math.floor(new Date(2026, 11, 25, 8, 5, 0).getTime() / 1000);
  assert.equal(formatWidgetAdjustText(mk("2027-01-08", 14, false), ts), "更新 08:05");
});

test("日期解析与边界校验", () => {
  assert.equal(parseYmd("2026-02-29"), null); // 非闰年
  assert.notEqual(parseYmd("2024-02-29"), null); // 闰年合法
  assert.equal(parseYmd("bad"), null);
  assert.equal(parseValidServerAdjust("2026-12-24", new Date(2026, 11, 25)), null);
  assert.equal(daysUntil(parseYmd("2027-01-08"), new Date(2026, 11, 25, 23, 50)), 14);
});
