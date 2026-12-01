// 探针结果渲染（被 index.html 以 type=module-free 的普通脚本引入）
window.renderProbe = function (r, el) {
  const lines = [
    `设备指纹 RAIL_DEVICEID：${r.hasRailDeviceId ? '有' : '没有'}`,
    `Cookie（${r.cookieNames.length} 个）：${r.cookieNames.join(', ') || '空'}`,
    `打开查票页：${r.initPage.status}`,
    `界面查询（干净地址）：${r.uiQuery.status}`,
    `  ${r.cleanUrl || ''}`,
    `对照（多加 _json_att= 空参数）：${r.withExtraParam.status}`,
    `结论：${r.verdict}`,
  ];
  el.textContent = lines.join('\n');
  el.hidden = false;
};
