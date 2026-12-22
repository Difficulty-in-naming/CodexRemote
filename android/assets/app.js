'use strict';
const $ = id => document.getElementById(id);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const icon = name => '<svg class="'+name+'" aria-hidden="true"><use href="#'+name+'"/></svg>';
const spin = '<i class="spinner" role="img" aria-label="执行中"></i>';
const dot = '<i class="dot" role="img" aria-label="未读"></i>';
const send = (op, fields={}) => Phone.request(JSON.stringify({op,id:current,...fields}));
const find = id => rows.find(r=>r.id===id);
const chat = () => find(current);
const running = r => r?.status === 'inProgress';
let rows=[], current='', project='', pending='', waiting=null, connected=false, fresh=false;
let page=[], expanded = JSON.parse(localStorage.expanded || 'null');
const log=$('transcript'), input=$('input');
const writerBusy=$('writerBusy');
const actions=$('actions'), preview=$('preview'), doc=$('documentText');
const queue=$('queue');
const picker=$('picker');
const depth={none:'关闭',minimal:'最低',low:'低',medium:'中',high:'高',xhigh:'极高',max:'Max',ultra:'Ultra',persistent:'持续',auto:'Auto'};
let canPick=false, menu=null, selection=null;
function draftKey() { return current || 'new:'+project; }
function saveDraft() { Phone.save('draft:'+draftKey(),input.value); }
function selectedModel() { return selection?.model || chat()?.model || menu?.model; }
function drawSelection() {
    const id=selectedModel(), item=menu?.choices.find(x=>x.id===id);
    const effort=selection?.effort || chat()?.effort || menu?.effort;
    $('model').querySelector('span').textContent=item?.name || id || '跟随 Codex';
    $('effort').querySelector('span').textContent=depth[effort] || effort || '思考深度';
    $('effort').classList.toggle('auto',effort==='auto');
}
function selectChoice(value) {
    selection=value;
    Phone.save('pick:'+draftKey(),value?JSON.stringify(value):'');
    picker.hidden=writerBusy.hidden=true;
    drawSelection();
}
function requestModels() {
    if (canPick && connected) send('models');
}
function renderPicker() {
    const isModel=picker.dataset.kind==='model';
    const id=selectedModel();
    const item=menu.choices.find(x=>x.id===id);
    const effort=selection?.effort || chat()?.effort || menu.effort;
    const row=(value,name,checked,note='')=>'<button data-choice="'+esc(value)+'" aria-pressed="'+checked+'"><span>'+
        esc(name)+(note?'<small>'+esc(note)+'</small>':'')+'</span></button>';
    let html=running(chat())?'<p>排队消息沿用当前设置。新选择在下一次直接发送时生效。</p>':'';
    if (isModel) {
        html+=row('','跟随 Codex',!selection,menu.model || '');
        for (const m of menu.choices) html+=row(m.id,m.name,!!selection && m.id===id);
    } else if (item?.levels.length) {
        if (item.auto && !item.levels.includes('auto'))
            html+=row('auto','Auto',effort==='auto','由 Codex++ 按每条消息选择深度');
        for (const level of item.levels) html+=row(level,depth[level] || level,level===effort);
    } else html+='<p>当前模型没有可选档位，请先选择其他模型。</p>';
    $('choices').innerHTML=html;
    $('choices').scrollTop=0;
}
for (const kind of ['model','effort']) $(kind).onclick=()=>{
    if (!connected || !canPick) return toast(connected?'请在电脑上打开新版连接程序。':'请先连接电脑。');
    picker.dataset.kind=kind;
    $('pickerTitle').textContent=kind==='model'?'选择模型':'思考深度';
    $('choices').innerHTML='<p>正在读取 Codex 设置…</p>';
    picker.hidden=false;
    $('closePicker').focus();
    requestModels();
};
$('closePicker').onclick=()=>picker.hidden=true;
picker.onclick=e=>{if(e.target===picker) picker.hidden=true;};
$('choices').onclick=e=>{
    const btn=e.target.closest('button');
    if (!btn) return;
    const value=btn.dataset.choice;
    if (!value) return selectChoice(null);
    if (picker.dataset.kind==='effort') return selectChoice({model:selectedModel(),effort:value});
    const m=menu.choices.find(x=>x.id===value);
    const currentLevel=selection?.effort || chat()?.effort || menu.effort;
    const keep=m.levels.includes(currentLevel) || (currentLevel==='auto' && m.auto);
    selectChoice({model:value,effort:keep?currentLevel:(m.levels.length?m.default:null)});
};
let queued=[], queuePending='', queueActions=false, queueHtml='';
function showQueue(items) {
    queued=items;
    queue.hidden=!items.length;
    const own=running(chat()) && chat().mine;
    const sendNow=own && queueActions ? '<button data-op="sendNow">立即发送</button>' : '';
    const status=own?'已排队':'电脑端已排队';
    const content=items.map(item=>'<div data-key="'+esc(item.id)+'"><p>'+esc(item.text)+
        '</p><span>'+status+'</span>'+sendNow+'<button data-op="withdraw">撤回</button></div>').join('');
    // Keep touch targets in place as the answer streams.
    if (queueHtml!==content) {
        queue.innerHTML=content;
        queueHtml=content;
    }
    for (const b of queue.querySelectorAll('button')) b.disabled=!connected || !!queuePending;
}
queue.onclick=e=>{
    const b=e.target.closest('button');
    if (!b || !connected || queuePending) return;
    queuePending=b.parentElement.dataset.key;
    const action={key:queuePending};
    if (b.dataset.op==='sendNow') action.turn=chat().turn;
    showQueue(queued);
    send(b.dataset.op,action);
};
let toastTimer;
const size=$('fontSize');
function applySize() {
    const atEnd=log.scrollHeight-log.scrollTop-log.clientHeight<70;
    document.documentElement.style.fontSize=size.value+'px';
    $('points').value=size.value;
    $('smaller').disabled=size.value===size.min;
    $('larger').disabled=size.value===size.max;
    localStorage.fontSize=size.value;
    if (!$('chat').hidden) {
        resize();
        fitUsage();
        if (atEnd) log.scrollTop=log.scrollHeight;
    }
}
size.value=localStorage.fontSize || size.defaultValue;
applySize();
size.oninput=applySize;
$('smaller').onclick=()=>{size.stepDown(); applySize();};
$('larger').onclick=()=>{size.stepUp(); applySize();};
$('resetFont').onclick=()=>{size.value=size.defaultValue; applySize();};
const panel=$('settings');
let available='', host='', updateTimer;
function refreshAlerts() {
    const s=JSON.parse(Phone.alerts());
    $('notify').checked=s.enabled;
    $('sound').checked=s.sound && !s.muted;
    $('sound').disabled=!s.enabled;
    const note=!s.allowed?'系统通知已关闭，点上方进入系统设置重新开启。':
        s.blocked?'聊天完成通知已被系统关闭。':
        s.enabled && s.sound && s.muted?'系统已将聊天完成通知静音。':'';
    $('alertNote').textContent=note;
    $('alertNote').hidden=!note;
}
for (const id of ['notify','sound']) $(id).onchange=()=>{
    Phone.setAlert(id==='sound',$(id).checked);
    refreshAlerts();
};
$('systemAlerts').onclick=()=>Phone.alertSettings();
document.querySelectorAll('.settings').forEach(b=>b.onclick=()=>{
    $('version').textContent=Phone.version();
    refreshAlerts();
    panel.hidden=false;
    panel.querySelector('.scroll').scrollTop=0;
    $('done').focus();
});
$('done').onclick=()=>{
    panel.hidden=true;
    if ($('checkUpdate').disabled) {
        Phone.cancelDownload();
        updateStatus('');
    }
};
panel.onclick=e=>{if(e.target===panel) $('done').click();};
function updateStatus(message,version='',busy=false) {
    clearTimeout(updateTimer);
    available=version;
    $('release').hidden=!message;
    $('updateStatus').textContent=message;
    $('install').hidden=!version;
    $('checkUpdate').disabled=busy;
    if (busy) updateTimer=setTimeout(()=>{
        Phone.cancelDownload();
        updateStatus('请求超时，请重新检查更新。');
    },60000);
}
$('checkUpdate').onclick=()=>{
    if (!connected) return updateStatus('连接电脑后才能检查更新。');
    if (!host) return updateStatus('请在电脑上重新打开新版连接程序。');
    updateStatus('正在检查…','',true);
    send('checkUpdate',{id:''});
};
$('install').onclick=()=>{
    const version=available;
    updateStatus('正在准备安装包…','',true);
    Phone.install(version);
};
function fitUsage() {
    const el=$('usage');
    el.classList.remove('compact');
    if ($('quota').offsetTop>$('speed').offsetTop) el.classList.add('compact');
}
function showUsage(m={}) {
    $('speed').textContent=(m.tps==null?'—':Math.round(m.tps))+' tok/s';
    $('hit').textContent='缓存命中 '+(m.hit==null?'—':m.hit.toFixed(2)+'%');
    const money=m.usd>0 && m.usd<.0001?'<$0.0001':'$'+m.usd?.toFixed(m.usd>0 && m.usd<.01?4:2);
    $('cost').textContent=m.usd==null?'会话 —':(m.partial?'部分约 ':'会话约 ')+money;
    $('quota').textContent='剩余 '+(m.remaining==null?'—':Math.round(m.remaining)+'%');
    fitUsage();
}
function toast(message) {
    $('toast').textContent=message;
    $('toast').hidden=false;
    clearTimeout(toastTimer);
    toastTimer=setTimeout(()=>$('toast').hidden=true,4200);
}
function activate(paired, target) {
    if (!panel.hidden) refreshAlerts();
    $('pair').hidden=paired;
    if (!paired) {
        $('chat').hidden=$('home').hidden=$('offline').hidden=true;
        return;
    }
    if (target) pending=target;
    if (!current && !fresh) $('home').hidden=false;
    if (!connected) offline('正在连接电脑…');
    if (current && connected) {
        Phone.visible(current);
        send('open');
    }
}
function offline(msg) {
    connected=false;
    picker.hidden=true;
    if (preview.dataset.loading) previewError('已断开，请重新连接后再打开文档。');
    if (available || $('checkUpdate').disabled) {
        Phone.cancelDownload();
        updateStatus('已断开，请重新连接电脑后再检查。');
    }
    showUsage();
    queuePending='';
    showQueue(queued);
    writerBusy.hidden=true;
    if ($('pair').hidden) {
        $('offline').hidden=false;
        $('offline').querySelector('span').textContent=msg;
    }
    if (waiting) {
        toast('连接中断，请核对记录后再发送');
        waiting=null;
    }
    controls();
}
function receive(m) {
    switch(m.type) {
    case 'paired':
        $('code').value='';
        activate(true,'');
        break;
    case 'offline': offline(m.message); break;
    case 'alerts': refreshAlerts(); break;
    case 'install': updateStatus(m.message); break;
    case 'update': {
        if (panel.hidden) break;
        const here=Phone.version().split('.').map(Number);
        const change=m.version.split('.').map((v,i)=>Number(v)-here[i]).find(n=>n!==0);
        if (change>0) updateStatus('发现新版本 '+m.version,m.version);
        else updateStatus('当前已是最新版本');
        break;
    }
    case 'usage':
        if (m.id===current) showUsage(m);
        break;
    case 'models':
        if (m.id!==current || $('chat').hidden) break;
        menu=m;
        if (selection && !m.choices.some(x=>x.id===selection.model &&
                (x.levels.includes(selection.effort) || (selection.effort==='auto' && x.auto) || (!x.levels.length && !selection.effort)))) {
            selectChoice(null);
            toast('之前选择的模型或思考深度已不可用，已改为跟随 Codex。');
        }
        drawSelection();
        if (!picker.hidden) renderPicker();
        break;
    case 'document':
        if (current!==m.id || preview.hidden || preview.dataset.loading!==m.key) break;
        if (m.error) return previewError(m.error);
        delete preview.dataset.loading;
        $('filename').textContent=m.name;
        if (!m.text) doc.textContent='空文档';
        else if (/\.md$/i.test(m.name)) {
            doc.classList.remove('plain');
            doc.innerHTML=md(m.text,false);
        } else doc.textContent=m.text;
        doc.scrollTop=0;
        break;
    case 'list': {
        const reconnect=!connected;
        connected=true;
        $('offline').hidden=true;
        rows=m.rows;
        host=m.host || '';
        canPick=m.modelPicker===true;
        queueActions=m.queueActions===true;
        if (current) showQueue(queued);
        if (!expanded) {
            expanded=[...new Set(rows.map(r=>r.project))].slice(0,2);
        }
        if (pending && find(pending)) {
            const id=pending;
            pending='';
            openChat(id);
        } else if (current && !chat() && !waiting) {
            goHome();
            toast('聊天已归档或不可用');
        } else if (current) {
            heading();
            if (reconnect) { send('open'); requestModels(); }
        } else if (fresh) heading();
        else renderList();
        if (fresh && reconnect) requestModels();
        if (!$('chat').hidden) drawSelection();
        controls();
        break;
    }
    case 'page': case 'older':
        if (current===m.id) {
            if (m.type==='page') showQueue(m.queue || []);
            renderPage(m);
        }
        break;
    case 'steered': case 'withdrawn': {
        if (current!==m.id) break;
        queuePending='';
        const item=queued.find(q=>q.id===m.key);
        showQueue(queued.filter(q=>q.id!==m.key));
        if (m.type==='steered') {
            toast('已发送到当前对话');
        } else {
            if (item && !input.value) { input.value=item.text; saveDraft(); resize(); }
            toast('已撤回');
        }
        break;
    }
    case 'sent': {
        let sent=waiting;
        waiting=null;
        if (m.queuedId && sent && current===m.id) {
            showQueue([...queued,{id:m.queuedId,text:sent.text.trim()}]);
        }
        if (sent && sent.key===draftKey() && sent.text===input.value && !$('chat').hidden) {
            input.value='';
            resize();
        }
        if (sent && Phone.saved('draft:'+sent.key)===sent.text) Phone.save('draft:'+sent.key,'');
        if (sent && m.id!==m.origin) {
            if (sent.selection) Phone.save('pick:'+m.id,JSON.stringify(sent.selection));
            if (!m.origin) Phone.save('pick:'+sent.key,'');
        }
        if (m.id!==m.origin && current===m.origin && (fresh || current) && (!sent || sent.key===draftKey())) {
            pending=m.id;
            if (find(m.id)) { pending=''; openChat(m.id); }
            if (m.origin) toast('已发送到新分支');
        }
        controls();
        break;
    }
    case 'error': {
        if (m.op==='models') {
            if (m.id===current && !picker.hidden) $('choices').textContent=m.message;
            break;
        }
        if (m.op==='document') {
            if (current===m.id && preview.dataset.loading) previewError(m.message);
            break;
        }
        if (m.op==='checkUpdate' || m.op==='downloadUpdate') {
            Phone.cancelDownload();
            updateStatus(m.message);
            break;
        }
        const sent=waiting;
        if (!m.op || m.op==='send' || m.op==='forkSend') waiting=null;
        if (!m.op || m.op==='withdraw' || m.op==='sendNow') {
            queuePending='';
            if (m.code==='unconfirmed' && current===m.id) {
                const item=queued.find(q=>q.id===m.key);
                if (item) {
                    input.value=[input.value, item.text].filter(Boolean).join('\n');
                    saveDraft();
                    resize();
                }
            }
            showQueue(queued);
        }
        $('older').disabled=false;
        if (['writerBusy','settingsBusy'].includes(m.code) && sent && current===m.id && input.value===sent.text) {
            const mismatch=m.code==='settingsBusy';
            writerBusy.querySelector('strong').textContent=mismatch?'当前设置无法用于排队':'电脑未接受排队请求，消息未发送';
            writerBusy.querySelector('p').textContent=mismatch?m.message:'可以稍后重试，或在新分支里带着上文继续。';
            $('retry').hidden=mismatch;
            $('inherit').hidden=!mismatch;
            $('fork').hidden=running(chat());
            writerBusy.hidden=false;
            log.scrollTop=log.scrollHeight;
        } else if (!queueActions && m.op==='send' && running(chat())) {
            toast('请在电脑上重启新版连接程序，输入内容已保留。');
        } else toast(m.message);
        controls();
        break;
    }
    }
}
function when(stamp) {
    let minutes=Math.floor((Date.now()/1000-stamp)/60);
    if (minutes<1) return '刚刚';
    if (minutes<60) return minutes+' 分钟';
    let d=new Date(stamp*1000), now=new Date();
    const days=Math.round((now.setHours(0,0,0,0)-d.setHours(0,0,0,0))/86400000);
    if (!days) return Math.floor(minutes/60)+' 小时';
    if (days===1) return '昨天';
    return (now.getFullYear()!==d.getFullYear()?d.getFullYear()+'/':'')+(d.getMonth()+1)+'/'+d.getDate();
}
function renderList() {
    const query=$('query').value.trim().toLowerCase();
    const groups=new Map();
    for (const row of rows) {
        if (query && !(row.name+' '+row.group).toLowerCase().includes(query)) continue;
        if (!groups.has(row.project)) groups.set(row.project,[]);
        groups.get(row.project).push(row);
    }
    let html='';
    for(const [id,items] of groups) {
        const show=!!query || expanded.includes(id);
        let active=false, unread=false, body='';
        for(const r of items) {
            const busy=running(r), blue=Phone.unread(r.id,r.turn);
            active ||= busy; unread ||= blue;
            if (show) body+='<button class="row" data-id="'+esc(r.id)+'"><span class="slot">'+(busy?spin:blue?dot:'')+
                '</span><span class="title">'+esc(r.name)+'</span><time>'+when(r.at)+'</time></button>';
        }
        html+='<div class="group"><button class="project" data-key="'+esc(id)+'" aria-expanded="'+show+'">'+
              icon('folder')+'<span class="title">'+esc(items[0].group)+'</span>'+
              (show?'':(unread?dot:'')+(active?spin:''))+'<span class="count">'+items.length+'</span>'+icon('chev')+'</button>'+body+'</div>';
    }
    $('groups').innerHTML=html||'<p class="empty">'+(query?'没有匹配的聊天':'还没有聊天，点右上角新建')+'</p>';
}
function chatMenu(id) {
    const row=find(id);
    if (!row) return;
    $('chatName').textContent=row.name;
    actions.dataset.chat=id;
    actions.hidden=false;
    $('copyLink').focus();
}
for (const id of ['copyLink','copyId']) $(id).onclick=()=>{
    Phone.copyChat(actions.dataset.chat,id==='copyLink');
    actions.hidden=true;
};
$('cancelCopy').onclick=()=>actions.hidden=true;
$('chatMenu').onclick=()=>chatMenu(current);
let hold;
function cancelHold() { clearTimeout(hold); }
for (const el of [$('groups'),$('chatMenu')]) {
    const selected=e=>el===$('chatMenu') ? current : e.target.closest('.row')?.dataset.id;
    el.oncontextmenu=e=>{
        const id=selected(e);
        if (id) { e.preventDefault(); cancelHold(); chatMenu(id); }
    };
    el.onpointerdown=e=>{
        cancelHold();
        const id=selected(e);
        if (e.button===0 && id) hold=setTimeout(()=>chatMenu(id),500);
    };
    el.onpointerup=el.onpointercancel=el.onpointerleave=cancelHold;
}
$('groups').onscroll=cancelHold;
$('groups').onclick=e=>{
    if (!actions.hidden) return;
    const row=e.target.closest('button');
    if (!row) return;
    if (row.dataset.id) return openChat(row.dataset.id);
    const key=row.dataset.key;
    if ($('query').value) {
        $('query').value='';
        expanded=[key];
    } else if (expanded.includes(key)) expanded=expanded.filter(k=>k!==key);
    else expanded.push(key);
    localStorage.expanded=JSON.stringify(expanded);
    renderList();
};
function heading() {
    $('chatMenu').hidden=!current;
    $('chat').classList.toggle('existing',!!current);
    const other=rows.some(r=>r.id!==current && r.status==='completed' && Phone.unread(r.id,r.turn));
    $('goBack').querySelector('.dot').hidden=!other;
    $('goBack').setAttribute('aria-label',other?'返回，有其他聊天已完成':'返回');
    $('head').querySelector('strong').textContent=chat()?.name || '新聊天';
    $('head').querySelector('small').textContent=chat()?.group || rows.find(r=>r.project===project)?.group || '未归入项目';
}
function openChat(id, key='') {
    closeOverlays();
    writerBusy.hidden=true;
    queuePending='';
    showQueue([]);
    pending='';
    current=id;
    fresh=!id;
    project=key;
    $('sheet').hidden=$('home').hidden=true;
    $('chat').hidden=false;
    showUsage();
    heading();
    page=[];
    $('history').innerHTML=id?'<p class="empty">载入聊天…</p>':'';
    $('older').hidden=$('bottom').hidden=true;
    input.value=Phone.saved('draft:'+draftKey());
    selection=JSON.parse(Phone.saved('pick:'+draftKey()) || 'null');
    menu=null;
    drawSelection();
    resize();
    controls();
    Phone.visible(id);
    if (id && connected) send('open');
    requestModels();
    if (fresh) input.focus();
}
function goHome() {
    closeOverlays();
    pending=current=project='';
    fresh=false;
    Phone.visible('');
    $('chat').hidden=true;
    $('home').hidden=false;
    if (connected) send('open');
    renderList();
}
function back() {
    if (!picker.hidden) picker.hidden=true;
    else if (!actions.hidden || !preview.hidden) closeOverlays();
    else if (!panel.hidden) $('done').click();
    else if (!$('sheet').hidden) $('sheet').hidden=true;
    else if (!$('chat').hidden) goHome();
    else if (!$('searchBar').hidden) $('clear').click();
    else if (!$('codeForm').hidden) $('manual').click();
    else return false;
    return true;
}
$('goBack').onclick=goHome;
$('find').onclick=()=>{
    $('searchBar').hidden=false;
    $('query').focus();
};
$('query').oninput=renderList;
$('clear').onclick=()=>{
    $('query').value='';
    $('searchBar').hidden=true;
    renderList();
};
$('compose').onclick=()=>{
    const options=new Map(rows.map(r=>[r.project,r.group]));
    options.set('-','未归入项目');
    $('projects').innerHTML=[...options].map(([id,name])=>'<button data-key="'+esc(id)+'">'+icon('folder')+esc(name)+'</button>').join('');
    $('sheet').hidden=false;
};
$('projects').onclick=e=>{
    const b=e.target.closest('button');
    if (b) openChat('',b.dataset.key);
};
$('cancel').onclick=()=>$('sheet').hidden=true;
$('sheet').onclick=e=>{if(e.target===$('sheet')) $('sheet').hidden=true;};
function closeOverlays() {
    cancelHold();
    actions.hidden=preview.hidden=picker.hidden=true;
    delete preview.dataset.loading;
    doc.textContent='';
}
function previewError(message) {
    delete preview.dataset.loading;
    doc.textContent=message;
}
for (const el of [actions,preview]) el.onclick=e=>{if (e.target===el) closeOverlays();};
$('closePreview').onclick=closeOverlays;
$('history').addEventListener('click',e=>{
    const link=e.target.closest('a[href]');
    if (!link) return;
    e.preventDefault();
    if (!connected) return toast('连接电脑后才能查看文档。');
    $('filename').textContent=link.textContent;
    doc.classList.add('plain');
    doc.textContent='正在加载…';
    preview.hidden=false;
    $('closePreview').focus();
    preview.dataset.loading=link.getAttribute('href');
    send('document',{key:preview.dataset.loading});
});
function md(text, links=true) {
    if (!text) return '';
    const html=marked.parse(text,{breaks:true,gfm:true});
    const safe=DOMPurify.sanitize(html,{ALLOWED_TAGS:['p','br','a','strong','em','ul','ol','li','s','hr','blockquote','pre','code','h1','h2','h3','h4','h5','table','thead','tbody','tr','th','td'],
        ALLOWED_ATTR:links?['href']:[],ALLOWED_URI_REGEXP:/^#doc-\d+-\d+$/,ALLOW_DATA_ATTR:false});
    return '<div class="markdown">'+safe.replace(/<table>/g,'<div class="grid"><table>').replace(/<\/table>/g,'</table></div>')+'</div>';
}
function duration(ms) {
    let seconds=Math.max(1,Math.round(ms/1000));
    return (seconds>=60?Math.floor(seconds/60)+' 分钟 ':'')+seconds%60+' 秒';
}
const bubble=text=>'<div class="bubble">'+esc(text)+'</div>';
function activityLog(items,active) {
    let html='', operations=[], count=0;
    function flush(end,busy) {
        if (!operations.length) {
            if (busy) html+='<div class="operation">'+spin+'</div>';
            return;
        }
        const title=count ? (busy?'正在执行 ':'执行了 ')+count+' 条命令' : '执行记录';
        const info=operations.map(op=>'<div class="action">'+esc(op.label)+
            (op.info?'<small>'+esc(op.info)+'</small>':'')+'</div>').join('');
        html+='<details class="batch" data-part="start-'+(end-operations.length)+'"><summary>'+
            (busy?spin:icon('term'))+title+icon('chev')+'</summary><div class="actionList">'+info+'</div></details>';
        operations=[];
        count=0;
    }
    items.forEach((item,i)=>{
        if ('text' in item || 'message' in item) {
            flush(i,false);
            html+=item.message ? bubble(item.message) : md(item.text);
        } else {
            operations.push(item);
            count+=item.cmd || 0;
        }
    });
    flush(items.length,active);
    return html;
}
function turn(t,m,last) {
    const active=t.status==='inProgress';
    let body=t.user.map(bubble).join('');
    let items=t.steps;
    if (!active) {
        body+=items.filter(s=>s.message).map(s=>bubble(s.message)).join('');
        items=items.filter(s=>!s.message);
    } else if (last && m.live) items=items.concat(m.live);
    const steps=activityLog(items,active && last);
    if (steps) {
        const record='<div class="progress">'+steps+'</div>';
        if (active) body+=record;
        else body+='<details class="process" data-part="process"><summary>'+
             (t.ms?'用时 '+duration(t.ms):'执行记录')+icon('chev')+'</summary>'+record+'</details>';
    }
    if (last && m.approval) {
        body+='<div class="approval">'+esc(m.approval.reason)+'<pre class="commandDetail">'+esc(m.approval.detail)+
          '</pre><button data-action="no">拒绝</button><button data-action="yes">允许这一次</button></div>';
    }
    return body+'<div class="reply">'+md(t.answer)+'</div>';
}
function renderPage(m) {
    const old=log.scrollHeight, top=log.scrollTop, first=!page.length, near=old-top-log.clientHeight<80;
    const older=m.type==='older';
    if (older || first || !m.turns.length || m.turns[0].seq<=page[0].seq) $('older').hidden=!m.more;
    $('older').disabled=false;
    const incoming=new Map(page.map(t=>[t.id,t]));
    for (const t of m.turns) incoming.set(t.id,t);
    page=[...incoming.values()].sort((a,b)=>a.seq-b.seq);
    const box=$('history');
    if (first) box.innerHTML='';
    // Desktop can resume a running turn in a new record with no user message.
    const visible=[];
    for (const t of page) {
        const prior=visible[visible.length-1];
        if (prior && running(prior) && !t.user.length && !prior.answer) {
            visible[visible.length-1]={...t,id:prior.id,user:prior.user,steps:prior.steps.concat(t.steps)};
        } else visible.push(t);
    }
    const nodes=new Map([...box.children].map(n=>[n.dataset.id,n]));
    for (const [id,n] of nodes) if (!visible.some(t=>t.id===id)) n.remove();
    visible.forEach((t,index)=>{
        let node=nodes.get(t.id);
        const last=index===visible.length-1;
        if(node && node.dataset.status===t.status && t.status!=='inProgress') return;
        if (!node) {
            node=document.createElement('article');
            node.dataset.id=t.id;
            node.className='turn';
            box.insertBefore(node,box.children[index] || null);
        }
        let open=new Set([...node.querySelectorAll('details[open]')].map(d=>d.dataset.part));
        node.dataset.status=t.status;
        node.innerHTML=turn(t,m,last);
        node.querySelectorAll('details').forEach(d=>d.open=open.has(d.dataset.part));
    });
    box.onclick=e=>{
        const b=e.target.closest('[data-action]');
        if(b && m.approval) send('approve',{key:m.approval.key,yes:b.dataset.action==='yes'});
    };
    if (older) log.scrollTop=top+log.scrollHeight-old;
    else if (first || near) log.scrollTop=log.scrollHeight;
    controls();
}
$('older').onclick=()=>{
    $('older').disabled=true;
    send('more',{before:page[0].seq});
};
log.onscroll=()=>$('bottom').hidden=log.scrollHeight-log.scrollTop-log.clientHeight<140;
$('bottom').onclick=()=>log.scrollTop=log.scrollHeight;
function controls() {
    const busy=running(chat()), hasText=!!input.value.trim();
    const stop=busy && chat().mine && !hasText;
    if (waiting || (busy && $('inherit').hidden)) writerBusy.hidden=true;
    $('submit').classList.toggle('stop',!!stop);
    $('submit').classList.toggle('queueing',busy && hasText);
    $('submit').setAttribute('aria-label',stop?'停止':busy?'排队发送':'发送');
    $('submit').disabled=!connected || !!waiting || (!stop && !hasText);
    $('compose').disabled=!connected;
    input.placeholder=busy?'回车排队':'输入消息';
}
function resize() {
    input.style.height='auto';
    input.style.height=input.scrollHeight+'px';
    controls();
}
input.oninput=()=>{saveDraft(); writerBusy.hidden=true; resize();};
// Android keyboards may emit beforeinput without an Enter keydown.
let shiftEnter=false;
input.onkeydown=e=>{
    if (e.key!=='Enter') return;
    shiftEnter=e.shiftKey;
    if (shiftEnter || e.isComposing || e.keyCode===229) return;
    e.preventDefault();
    if (!e.repeat) submitMessage('send');
};
input.onkeyup=input.onblur=()=>{shiftEnter=false;};
input.onbeforeinput=e=>{
    if (shiftEnter || e.isComposing || !['insertLineBreak','insertParagraph'].includes(e.inputType)) return;
    e.preventDefault();
    submitMessage('send');
};
function submitMessage(op, inherit=false) {
    if ($('submit').disabled) return;
    if (!input.value.trim()) return;
    const fields={project:project||'-',text:input.value.trim()};
    if (selection && !inherit) {
        if (!canPick) return toast('请先连接支持切换模型的电脑端。');
        fields.selection=selection;
    }
    waiting={key:draftKey(),text:input.value,selection:fields.selection};
    send(op,fields);
    controls();
    log.scrollTop=log.scrollHeight;
}
$('retry').onclick=()=>submitMessage('send');
$('inherit').onclick=()=>submitMessage('send',true);
$('fork').onclick=()=>submitMessage('forkSend');
$('editor').onsubmit=e=>{
    e.preventDefault();
    if ($('submit').disabled) return;
    if ($('submit').classList.contains('stop')) return send('stop',{turn:chat().turn});
    submitMessage('send');
};
$('scan').onclick=()=>Phone.scan();
$('manual').onclick=()=>{
    const f=$('codeForm');
    f.hidden=!f.hidden;
    $('manual').textContent=f.hidden?'粘贴配对码':'取消';
    if (!f.hidden) $('code').focus();
};
$('codeForm').onsubmit=e=>{e.preventDefault(); Phone.pair($('code').value);};
$('reconnect').onclick=()=>{
    closeOverlays();
    Phone.forget();
    current=project=pending='';
    rows=[];page=[];fresh=false;
    menu=selection=null;
    $('history').innerHTML=$('groups').innerHTML=input.value='';
    $('sheet').hidden=true;
    activate(false,'');
};
window.addEventListener('resize',()=>{fitUsage(); if(document.activeElement===input) log.scrollTop=log.scrollHeight;});
setInterval(()=>{if (!$('home').hidden && rows.length) renderList();},60000);
