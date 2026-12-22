"""Web UI checks: standalone assets, not an Android device test."""
from playwright.sync_api import sync_playwright
from pathlib import Path
import time

base=Path(__file__).resolve().parent
directory=base.parent/"ui-preview"
directory.mkdir(exist_ok=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(channel="chrome",headless=True)
    p=browser.new_page(viewport={"width":393,"height":814},device_scale_factor=1)
    errors=[]
    p.on("pageerror",lambda error:errors.append(str(error)))
    p.on("console",lambda msg:print(msg.text[:180]) if msg.type=='error' else None)
    p.add_init_script("""window.calls=[];window.dots=new Set(['0']);
        window.options={enabled:true,sound:true,allowed:true};
        window.Phone={visible:id=>dots.delete(id),request:s=>calls.push(JSON.parse(s)),unread:id=>dots.has(id),
            saved:key=>localStorage.getItem(key)||'',save:(key,value)=>value?localStorage.setItem(key,value):localStorage.removeItem(key),
            copyChat:(id,link)=>calls.push({id,link}),
            version:()=>'1.0.7', alerts:()=>JSON.stringify(options),setAlert:(s,on)=>options[s?'sound':'enabled']=on,
            install:version=>calls.push({version}),cancelDownload:()=>{},alertSettings:()=>calls.push('settings')}""")
    p.goto((base/'android/assets/index.html').as_uri())
    p.evaluate("activate(false,'')")
    p.screenshot(path=directory/'pair.png')
    rows=[]
    for g,titles in {
        "停车游戏":["调整关卡结算弹窗","修复车辆转弯抖动","优化停车场阴影","整理上架截图"],
        "厨房整理":["厨房关卡道具摆放","优化拖拽手感","检查新手引导"],
        "构建工具":["打包配置","核对版本","编译记录"],"游戏美术":["道具","按钮","活动","弹窗","场景"],
        "Codex 远程":["通知","折叠"],"未归入项目":["聊天"]}.items():
        for i,n in enumerate(titles):
            rows.append(dict(id=str(len(rows)),name=n,project=g,group=g,at=int(time.time())-[0,720,3600,86400,91000][i],status='inProgress' if len(rows)==4 else 'completed',turn='turn-1'))
    p.evaluate("activate(true,'')")
    p.evaluate("m=>receive(m)",dict(type='list',rows=rows))
    p.screenshot(path=directory/'list.png')
    p.locator('.project').first.click()
    assert not p.locator('[data-id="0"]').count() and p.locator('.project .dot').count()==1
    p.locator('.project').first.click()
    p.locator('.row').first.click(delay=620)
    assert p.locator('#actions').is_visible() and p.locator('#chat').is_hidden()
    p.screenshot(path=directory/'actions.png')
    p.locator('#copyId').click()
    assert p.evaluate("calls.at(-1)")==dict(id='0',link=False) and p.locator('.row .dot').count()==1
    p.locator('[data-id="0"]').click()
    assert p.evaluate("calls.at(-1).op")=="open"
    assert not p.locator('#goBack .dot').is_visible()
    p.locator('#chatMenu').click()
    p.locator('#copyLink').click()
    assert p.evaluate("calls.at(-1)")==dict(id='0',link=True)
    p.evaluate("dots.add('1')")
    p.evaluate("m=>receive(m)",dict(type='list',rows=rows,host='1.0.5'))
    assert p.locator('#goBack .dot').is_visible()
    p.evaluate("receive({type:'usage',id:'0',tps:23.9,hit:98.97,usd:9.15,remaining:18})")
    p.evaluate("receive({type:'usage',id:'1',remaining:70})")
    assert p.locator('#usage span').all_text_contents()==['24 tok/s','缓存命中 98.97%','会话约 $9.15','剩余 18%']
    payload=dict(type='page',id='0',turns=[
        dict(id='t1',seq=0,user=["结算弹窗有点挤，帮我把奖励和下一关按钮拉开一点。"],ms=199000,steps=[{"label":"已运行命令","info":"退出码 0"},{"text":"我先检查奖励区和按钮的间距，保留原来的点击范围。"},{"label":"执行了 2 条命令","info":"退出码 0"}],status='completed',answer='已调整结算弹窗，奖励和按钮之间多留了 16 像素。\n\n### 布局调整\n\n| 调整项 | 修改前 | 修改后 |\n|---|---|---|\n| 奖励下方间距 | 12 px | 28 px |\n| 按钮高度 | 48 px | 48 px |\n\n按钮大小不变，点击区域也保持原样。'),
        dict(id='t2',seq=1,user=['小屏手机上会不会挡住奖励？'],steps=[],status='completed',answer="小屏上会优先保留奖励和按钮。如果高度不够，就缩小顶部插画。<img src=x onerror=bad()>")])
    payload['turns'][1]['answer']+='\n\n[查看精简列表](#doc-497-276) <a href="javascript:bad()"></a>'
    p.evaluate("m=>receive(m)",payload)
    assert p.locator('.reply a[href]').count()==1
    p.get_by_text('查看精简列表').click()
    assert p.evaluate('calls.at(-1)')==dict(op='document',id='0',key='#doc-497-276')
    packet=dict(type='document',id='0',key='#doc-497-276',name='skill-list.txt',text='精简列表\n\n- 工具一\n- 工具二\n<script>bad()</script>')
    p.evaluate('m=>receive(m)',packet)
    assert p.locator('#documentText').text_content()==packet['text'] and not p.locator('#documentText script').count()
    p.evaluate("back()")
    assert p.locator('#preview').is_hidden() and p.locator('#chat').is_visible()
    p.get_by_text('查看精简列表').click()
    p.evaluate("back()")
    p.evaluate('m=>receive(m)',packet)
    assert p.locator('#preview').is_hidden() and not p.locator('#documentText').text_content()
    payload['turns'][1]['answer']=payload['turns'][1]['answer'].split('\n\n[查看精简列表]')[0]
    p.evaluate("openChat('0')")
    p.evaluate("m=>receive(m)",payload)
    assert p.locator('table').is_visible() and not p.locator('.progress').is_visible() and not p.locator('img').count()
    p.locator('#input').fill('再看看横屏效果')
    p.locator('#input').blur()
    p.screenshot(path=directory/'fold.png')
    p.locator('.process>summary').click()
    assert p.locator('.progress').is_visible()
    p.screenshot(path=directory/'open.png',animations="disabled")
    font=lambda sel: p.locator(sel).first.evaluate("e=>getComputedStyle(e).fontSize")
    assert font('.reply')=='14px' and font('.row')=='14px'
    p.locator('#chat .settings').click()
    p.locator('#sound').click()
    assert not p.locator('#sound').is_checked() and p.locator('#notify').is_checked()
    p.locator('#notify').click()
    assert p.locator('#sound').is_disabled()
    p.locator('#notify').click()
    p.locator('#sound').click()
    p.locator('#checkUpdate').click()
    assert p.evaluate('calls.at(-1).op')=='checkUpdate'
    p.evaluate("receive({type:'update',version:'1.0.7'})")
    assert p.locator('#install').is_hidden() and '最新版本' in p.locator('#release').inner_text()
    p.locator('#checkUpdate').click()
    p.evaluate("receive({type:'update',version:'1.0.10'})")
    p.screenshot(path=directory/'settings.png')
    p.locator('#install').click()
    assert p.evaluate('calls.at(-1).version')=='1.0.10'
    p.evaluate("receive({type:'install',message:'校验失败'})")
    assert p.locator('#checkUpdate').is_enabled()
    p.locator('#smaller').click()
    assert font('.reply')=='13px' and font('.bubble')=='13px'
    p.screenshot(path=directory/'font.png')
    p.locator('#fontSize').press('End')
    assert font('.reply')=='20px'
    assert p.locator('#usage').evaluate("e=>e.scrollWidth<=e.clientWidth")
    p.locator('#resetFont').click()
    p.locator('#done').click()
    assert font('.reply')=='14px'
    p.locator('#submit').click()
    assert p.evaluate("calls.at(-1).text")=="再看看横屏效果"
    p.evaluate("receive({type:'sent',origin:'0',id:'0',queuedId:'queued-1'})")
    assert not p.locator('#input').input_value()
    assert '再看看横屏效果' in p.locator('#queue').inner_text()
    assert p.locator('#writerBusy').is_hidden()
    p.locator('#queue button').click()
    assert p.evaluate('calls.at(-1)')==dict(op='withdraw',id='0',key='queued-1')
    p.evaluate("receive({type:'withdrawn',id:'0',key:'queued-1'})")
    assert p.locator('#queue').is_hidden()
    assert p.locator('#input').input_value()=='再看看横屏效果'
    p.locator('#toast').wait_for(state='hidden')
    p.locator('#submit').click()
    busy=dict(type='error',op='send',code='writerBusy',id='0',message='原聊天被占用')
    p.evaluate("m=>receive(m)",busy)
    assert p.locator('#input').input_value()=='再看看横屏效果'
    assert p.locator('#writerBusy').is_visible() and p.evaluate("calls.at(-1).op")=='send'
    p.screenshot(path=directory/'writer-busy.png')
    p.locator('#retry').click()
    assert p.evaluate("calls.at(-1).op==='send' && calls.at(-1).id==='0'")
    p.evaluate("m=>receive(m)",busy)
    p.locator('#input').fill('再看看横屏效果。')
    assert not p.locator('#writerBusy').is_visible()
    p.locator('#submit').click()
    p.evaluate("m=>receive(m)",busy)
    p.locator('#fork').click()
    assert p.evaluate("calls.at(-1)") == dict(op='forkSend',id='0',project='-',text='再看看横屏效果。')
    p.evaluate("receive({type:'sent',origin:'0',id:'branch'})")
    rows.append(dict(rows[0],id='branch',name='分支测试'))
    p.evaluate("m=>receive(m)",dict(type='list',rows=rows))
    assert p.locator('#head strong').inner_text()=='分支测试' and not p.locator('#input').input_value()
    p.locator('#goBack').click()
    p.locator('[data-id="0"]').click()
    p.evaluate("m=>receive(m)",payload)
    p.locator('#input').fill('再看看横屏效果')
    p.locator('#submit').click()
    p.evaluate("receive({type:'sent',origin:'0',id:'0'})")
    rows[0].update(mine=True,status='inProgress')
    p.evaluate("m=>receive(m)",dict(type='list',rows=rows))
    active=dict(id='t3',seq=2,user=['再看看横屏效果'],status='inProgress',answer='',
        steps=[{'cmd':3,'label':'执行了 3 条命令'},{'text':'我先查看布局。'},{'message':'先看小屏'},
               {'cmd':4,'label':'执行了 4 条命令'},{'label':'编辑了 1 个文件','info':'Panel.cs'},
               {'label':'查看图片'},{'cmd':9,'label':'执行了 9 条命令'}])
    payload['turns'].append(active)
    p.evaluate("m=>receive(m)",payload)
    latest=p.locator('.turn').last
    assert latest.locator('summary').all_text_contents()==['执行了 3 条命令','正在执行 13 条命令']
    assert 'Panel.cs' not in latest.inner_text() and '查看图片' not in latest.inner_text()
    assert latest.inner_text().index('先看小屏')>latest.inner_text().index('查看布局')
    latest.locator('summary').last.click()
    assert 'Panel.cs' in latest.inner_text()
    active['steps'].append({'cmd':1,'label':'已运行命令'})
    p.evaluate("m=>receive(m)",payload)
    assert '正在执行 14 条命令' in latest.inner_text() and 'Panel.cs' in latest.inner_text()
    continuation=dict(id='t4',seq=3,user=[],status='inProgress',steps=[{'cmd':1,'label':'已运行命令'}],answer='')
    payload['turns'].append(continuation)
    p.evaluate("m=>receive(m)",payload)
    assert '正在执行 15 条命令' in latest.inner_text() and 'Panel.cs' in latest.inner_text()
    continuation.update(status='completed',ms=40000,answer='已完成。')
    p.evaluate("m=>receive(m)",payload)
    assert '用时 40 秒' in latest.inner_text() and 'Panel.cs' not in latest.inner_text()
    assert '已完成。' in latest.inner_text() and '先看小屏' in latest.inner_text()
    p.locator('#submit').click()
    assert p.evaluate("calls.at(-1).op")=="stop"
    p.evaluate("m=>receive(m)",dict(type='list',rows=rows,queueActions=True))
    entry=p.locator('#input')
    entry.fill('也检查一下横屏布局')
    count=p.evaluate("calls.length")
    entry.evaluate("e=>e.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',isComposing:true}))")
    entry.press('Shift+Enter')
    assert entry.input_value().endswith('\n') and p.evaluate("calls.length")==count
    entry.press('Enter')
    assert p.evaluate("calls.at(-1)") == dict(op='send',id='0',text='也检查一下横屏布局',project='-')
    p.evaluate("receive({type:'sent',origin:'0',id:'0',queuedId:'first'})")
    assert not entry.input_value()
    entry.fill('先把两个按钮的间距改成 16 像素')
    entry.evaluate("e=>e.dispatchEvent(new InputEvent('beforeinput',{inputType:'insertLineBreak',cancelable:true}))")
    assert p.evaluate("calls.length")==count+2
    p.evaluate("receive({type:'sent',origin:'0',id:'0',queuedId:'second'})")
    now=p.locator('#queue [data-op=sendNow]')
    assert now.count()==2 and now.last.inner_text()=='立即发送'
    assert p.locator('#queue').bounding_box()['y'] < entry.bounding_box()['y']
    p.screenshot(path=directory/'queue-active.png',animations='disabled')
    now.last.click()
    assert now.last.is_disabled()
    assert p.evaluate('calls.at(-1)')==dict(op='sendNow',id='0',key='second',turn=rows[0]['turn'])
    p.evaluate("receive({type:'steered',id:'0',key:'second'})")
    assert now.count()==1 and '也检查一下横屏布局' in p.locator('#queue').inner_text()
    p.evaluate("m=>receive(m)",dict(payload,queue=[]))
    entry.press('Enter')
    assert p.evaluate('calls.at(-1).op')=='sendNow'
    rows[0]['mine']=False
    p.evaluate("m=>receive(m)",dict(type='list',rows=rows))
    p.locator('#input').fill('调整后也看一下横屏效果')
    assert p.locator('#submit').get_attribute('aria-label')=='排队发送'
    p.locator('#submit').click()
    assert p.evaluate("calls.at(-1).op==='send' && calls.at(-1).id==='0'")
    assert p.locator('#submit').is_disabled()
    p.evaluate("receive({type:'sent',origin:'0',id:'0',queuedId:'queued-2'})")
    assert '已排队' in p.locator('#queue').inner_text()
    assert now.count()==0
    p.locator('#input').blur()
    p.screenshot(path=directory/'queue.png',animations='disabled')
    p.evaluate("m=>receive(m)",dict(payload,queue=[]))
    assert p.locator('#queue').is_hidden()
    p.locator('#goBack').click()
    p.locator('#find').click()
    p.locator('#query').fill('结算')
    assert p.locator('.row').count()==1
    p.locator('#clear').click()
    p.locator('#compose').click()
    p.locator('#projects button').first.click()
    assert p.locator('#chatMenu').is_hidden()
    assert p.locator('#head strong').inner_text()=="新聊天"
    p.locator('#goBack').click()
    p.locator('[data-id="1"]').click()
    assert not p.locator('#goBack .dot').is_visible()
    p.locator('#goBack').click()
    p.locator('#home .settings').click()
    p.locator('#smaller').click()
    p.reload()
    assert p.locator('#fontSize').input_value()=='13'
    def restore():
        p.evaluate("m=>{activate(true,'');receive(m)}",dict(type='list',modelPicker=True,rows=rows))
        p.locator('[data-id="1"]').click()
        assert p.evaluate("calls.at(-1).op")=="models"
    restore()
    p.locator('#input').fill('还没发的草稿\n保留第二行')
    p.reload()
    restore()
    assert p.locator('#input').input_value()=='还没发的草稿\n保留第二行'
    choices=[dict(id='first',name='GPT-6.3-Astra',levels=['low','high'],default='high',auto=False),
             dict(id='second',name='GPT-6.2-Sol',levels=['medium','high','xhigh'],default='medium',auto=True)]
    def pick(kind):
        p.locator('#'+kind).click()
        p.evaluate('m=>receive(m)',dict(type='models',id='1',choices=choices,model='first',effort='low'))
    pick('effort')
    assert not p.locator('[data-choice=auto]').count()
    p.locator('#closePicker').click()
    pick('model')
    p.locator('[data-choice=second]').click()
    pick('effort')
    assert not p.locator('[data-choice=low]').count()
    p.screenshot(path=directory/'effort.png')
    p.locator('[data-choice=auto]').click()
    p.locator('#goBack').click()
    p.locator('[data-id="2"]').click()
    assert not p.locator('#input').input_value()
    p.reload()
    restore()
    assert p.locator('#effort').inner_text()=='Auto'
    p.locator('#submit').click()
    assert p.evaluate("calls.at(-1).selection")==dict(model='second',effort='auto')
    p.evaluate("receive({type:'error',op:'send',id:'1',code:'settingsBusy',message:'沿用原设置'})")
    assert p.locator('#inherit').is_visible() and p.locator('#input').input_value()
    p.locator('#inherit').click()
    assert 'selection' not in p.evaluate("calls.at(-1)")
    p.locator('#input').fill('发送过程中继续编辑')
    p.evaluate("receive({type:'sent',origin:'1',id:'1'})")
    assert p.evaluate("Phone.saved('draft:1')")=='发送过程中继续编辑'
    p.locator('#submit').click()
    p.evaluate("receive({type:'sent',origin:'1',id:'1'})")
    assert not p.evaluate("Phone.saved('draft:1')")
    assert not errors,errors
    browser.close()
    print('OK: project toggles, unread, search, sanitized Markdown, process, send, stop, new chat')
