package cn.xianyum.evreport.config

/** 手机扫码后打开的表单页：纯内联 HTML/CSS/JS，不依赖任何外部资源，局域网离线可用。 */
object PhoneConfigPage {

    fun html(initialConfigJson: String): String =
        TEMPLATE.replace("__INITIAL__", escapeForScript(initialConfigJson))

    /** 防止配置里的字符串提前闭合 script 标签或破坏 JS 语法。 */
    private fun escapeForScript(json: String): String = json
        .replace("&", "\\u0026")
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")

    private val TEMPLATE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>车机遥测 · Webhook 配置</title>
<style>
:root{color-scheme:dark}
body{margin:0;background:#0d1117;color:#e6edf3;font:15px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;padding:16px 16px 32px}
h1{font-size:18px;margin:4px 0}
p.sub{color:#8b98a8;font-size:13px;margin:0 0 16px}
label{display:block;color:#c3ccd7;font-size:13px;margin:14px 0 6px}
input[type=text],input[type=url],input[type=password]{width:100%;box-sizing:border-box;background:#0f141b;border:1px solid #2a3441;border-radius:10px;color:#e6edf3;padding:11px 12px;font-size:15px;outline:none}
input:focus{border-color:#3b82f6}
.row{display:flex;gap:8px;margin-top:8px}
.row .k{flex:0 0 38%}
.row .v{flex:1;min-width:0}
.del{flex:0 0 auto;background:transparent;border:1px solid #2a3441;border-radius:10px;color:#8b98a8;padding:0 12px;font-size:14px}
button.add{margin-top:10px;width:100%;background:#1c232d;border:1px solid #2a3441;border-radius:10px;color:#e6edf3;padding:10px;font-size:14px}
button.send{margin-top:18px;width:100%;background:#2563eb;border:0;border-radius:10px;color:#fff;padding:13px;font-size:16px;font-weight:600}
button.send:disabled{opacity:.5}
.hint{color:#8b98a8;font-size:12px;margin:8px 0 0}
.show{display:flex;align-items:center;gap:8px;color:#8b98a8;font-size:13px;margin-top:10px}
.show input{width:auto;margin:0}
#status{margin-top:14px;font-size:14px;white-space:pre-wrap;word-break:break-all}
.ok{color:#34d399}
.err{color:#f87171}
</style>
</head>
<body>
<h1>车机遥测 · Webhook 配置</h1>
<p class="sub">填写后点「发送到车机」，保存成功即可关闭本页。</p>

<label for="url">Webhook URL</label>
<input id="url" type="url" inputmode="url" placeholder="https://example.com/telemetry" autocomplete="off" autocapitalize="off" spellcheck="false">

<label>自定义请求头（可选）</label>
<div id="headers"></div>
<button class="add" type="button" id="add">＋ 添加请求头</button>
<label class="show"><input id="show" type="checkbox"> 显示请求头的值</label>
<p class="hint">名称和值需成对填写；留空的行不会发送。配置只保存在车机上。</p>

<button class="send" type="button" id="send">发送到车机</button>
<div id="status"></div>

<script>
var initial = __INITIAL__;
var box = document.getElementById('headers');
var showBox = document.getElementById('show');

function applyMask() {
  var rows = box.querySelectorAll('.row');
  for (var i = 0; i < rows.length; i++) {
    var v = rows[i].querySelector('.v');
    v.type = showBox.checked ? 'text' : 'password';
  }
}

function addRow(k, v) {
  var row = document.createElement('div');
  row.className = 'row';
  var ki = document.createElement('input');
  ki.className = 'k';
  ki.type = 'text';
  ki.placeholder = '名称，如 Authorization';
  ki.value = k || '';
  ki.autocomplete = 'off';
  ki.spellcheck = false;
  var vi = document.createElement('input');
  vi.className = 'v';
  vi.type = showBox.checked ? 'text' : 'password';
  vi.placeholder = '值';
  vi.value = v || '';
  vi.autocomplete = 'off';
  vi.spellcheck = false;
  var del = document.createElement('button');
  del.className = 'del';
  del.type = 'button';
  del.textContent = '删';
  del.onclick = function () { row.remove(); };
  row.appendChild(ki);
  row.appendChild(vi);
  row.appendChild(del);
  box.appendChild(row);
}

if (initial && initial.url) document.getElementById('url').value = initial.url;
if (initial && initial.headers && initial.headers.length) {
  for (var i = 0; i < initial.headers.length; i++) addRow(initial.headers[i].key, initial.headers[i].value);
} else {
  addRow('', '');
}
showBox.onchange = applyMask;
document.getElementById('add').onclick = function () { addRow('', ''); };

var statusEl = document.getElementById('status');
var sendBtn = document.getElementById('send');
sendBtn.onclick = function () {
  var headers = [];
  var rows = box.querySelectorAll('.row');
  for (var i = 0; i < rows.length; i++) {
    var k = rows[i].querySelector('.k').value.trim();
    var v = rows[i].querySelector('.v').value.trim();
    if (k || v) headers.push({ key: k, value: v });
  }
  sendBtn.disabled = true;
  statusEl.className = '';
  statusEl.textContent = '正在发送…';
  fetch(location.pathname, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ url: document.getElementById('url').value.trim(), headers: headers })
  }).then(function (r) { return r.json(); }).then(function (res) {
    if (res.ok) {
      statusEl.className = 'ok';
      statusEl.textContent = '已保存到车机，可以关闭本页。';
    } else {
      statusEl.className = 'err';
      statusEl.textContent = res.error || '保存失败';
      sendBtn.disabled = false;
    }
  }).catch(function () {
    statusEl.className = 'err';
    statusEl.textContent = '无法连接车机，请确认手机与车机在同一 Wi-Fi，并在车机上刷新二维码后重新扫码。';
    sendBtn.disabled = false;
  });
};
</script>
</body>
</html>
"""
}
