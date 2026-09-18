"""生成可独立打开的设计画布，以及可编辑 Excalidraw 元素。"""
from pathlib import Path
import json, html
root=Path(__file__).parent
W,H=2600,1860
svg=[]; elements=[]; counter=0
colors={'ink':'#203b3d','muted':'#718681','line':'#d7e4dd','green':'#177c6b','pale':'#eef6f0','orange':'#a56a3b'}
def element(kind,x,y,w,h,**extra):
 global counter
 counter+=1
 e=dict(id=f'element-{counter}',type=kind,x=x,y=y,width=w,height=h,angle=0,strokeColor=colors['line'],backgroundColor='transparent',fillStyle='solid',strokeWidth=1,strokeStyle='solid',roughness=0,opacity=100,groupIds=[],frameId=None,index=None,roundness=None,seed=counter*1237,version=1,versionNonce=counter*431,isDeleted=False,boundElements=None,updated=1,link=None,locked=False)
 e.update(extra);elements.append(e);return e

def rect(x,y,w,h,fill='#ffffff',stroke=None,r=14):
 stroke=stroke or colors['line']
 svg.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" fill="{fill}" stroke="{stroke}"/>')
 element('rectangle',x,y,w,h,backgroundColor=fill,strokeColor=stroke,roundness={'type':3})
def text(x,y,content,size=20,color=None,bold=False,line=1.55):
 color=color or colors['ink'];lines=content.split('\n');maxlen=max(len(s) for s in lines)
 svg.append(f'<text x="{x}" y="{y+size}" font-size="{size}" font-weight="{600 if bold else 400}" fill="{color}">'+''.join(f'<tspan x="{x}" dy="{0 if i==0 else size*line}">{html.escape(s)}</tspan>' for i,s in enumerate(lines))+'</text>')
 element('text',x,y,maxlen*size,len(lines)*size*line,text=content,fontSize=size,fontFamily=3,textAlign='left',verticalAlign='top',containerId=None,originalText=content,autoResize=True,lineHeight=line,strokeColor=color,backgroundColor='transparent',baseline=size)
def arrow(x1,y1,x2,y2,label=None):
 svg.append(f'<path d="M{x1} {y1} L{x2} {y2}" fill="none" stroke="#80a79a" stroke-width="2" marker-end="url(#arrow)"/>')
 if x2 < x1 and y2 == y1:
  element('arrow',x2,y2,x1-x2,0,strokeColor='#80a79a',strokeWidth=2,points=[[0,0],[x1-x2,0]],startBinding=None,endBinding=None,startArrowhead='arrow',endArrowhead=None,elbowed=False)
 else:
  element('arrow',x1,y1,abs(x2-x1),abs(y2-y1),strokeColor='#80a79a',strokeWidth=2,points=[[0,0],[x2-x1,y2-y1]],startBinding=None,endBinding=None,startArrowhead=None,endArrowhead='arrow',elbowed=False)
 if label:text((x1+x2)/2-40,(y1+y2)/2-35,label,13,colors['muted'])
def tag(x,y,label,w=88,tone='green'):
 rect(x,y,w,30,'#eef6f0' if tone=='green' else '#fff2e4',r=6);text(x+11,y+5,label,14,colors['green'] if tone=='green' else colors['orange'])
def section(x,y,w,h,n,title,sub):
 rect(x,y,w,h);text(x+26,y+23,n,15,colors['green'],True);text(x+66,y+19,title,25,bold=True);text(x+26,y+62,sub,16,colors['muted'])

text(60,38,'NEBULA / DOCUMENT MAINTENANCE AGENT',17,colors['green'],True)
text(60,75,'从版本资料，到一处可核验的修改。',43,bold=True)
text(60,139,'依赖文档维护智能体 · 详细设计画布 / 2026.09.18',20,colors['muted'])
tag(2090,68,'设计原型 · 模拟数据',275,'orange')
text(2090,113,'受控写工具尚未实现',19,colors['orange'])
text(2090,145,'画布用于说明示例，不是运行平台',15,colors['muted'])

section(60,210,790,420,'01','一个任务，一份文档','Atlas SDK 为虚构产品；本地资料便于重复验证。')
text(87,312,'用户要求',16,colors['green'],True)
text(87,346,'更新到最新的 1.x 稳定版，\n其他内容保持不变。',26,bold=True)
rect(87,443,736,103,'#f7faf8')
text(109,461,'− 当前依赖：Atlas SDK 1.4.0',23,'#a35443')
text(109,501,'+ 当前依赖：Atlas SDK 1.4.2',23,colors['green'])
text(87,573,'排除：1.5.0-beta.1（预发布） / 2.0.0（跨主版本）',18,colors['muted'])

section(880,210,780,420,'02','三个工具，真实职责','工具不编排整个任务；模型根据结果选择下一步。')
for i,(name,body,tone) in enumerate([
 ('search_releases','查版本 → 候选与资料引用',colors['green']),
 ('read_document','读文档 → 原文与整文件 SHA-256',colors['green']),
 ('replace_text','精确替换一次 → diff 与效果凭据',colors['orange'])]):
 y=311+i*94
 rect(907,y,726,78,'#f7faf8' if i<2 else '#fff7ed')
 text(926,y+12,name,22,tone,True)
 text(926,y+45,body,17,colors['muted'])

section(1690,210,850,420,'03','复用内核，补齐写契约','只读执行主线已有；橙色表示本设计拟扩展。')
text(1717,316,'现有 Nebula',18,colors['green'],True)
text(1717,351,'Runtime / Spring AI 工具循环\n策略、Schema、权限、预算与已确认快照',21)
text(1717,436,'必要扩展',18,colors['orange'],True)
text(1717,471,'显式写授权 / 持久操作记录\n取消与超时后的效果核验 / 协议兼容',21)
text(1717,568,'不新增第二个 Agent 循环，不伪装成只读工具。',18,colors['muted'])

section(60,660,2480,380,'04','一次可能的执行过程','轨迹不是固定脚本规范：查询、建议、无需修改时会走不同分支。')
steps=[('用户输入','入口确定模式与权限','应用入口'),('读取与查询','收集原文、候选与依据','ToolExecutor'),('模型提出替换','选择 1.4.2 与准确原文','模型决策'),('受控写入','范围 / 指纹 / 唯一匹配','拟扩展能力'),('再次读取','实际内容匹配预期','read_document'),('验收与确认','凭据完整，提交结果','TaskPolicy + Store')]
for i,(title,body,code) in enumerate(steps):
 x=90+i*405
 rect(x,787,370,153,'#fff7ed' if i==3 else '#f5f9f6')
 text(x+19,805,f'{i+1:02d}',16,colors['orange'] if i==3 else colors['green'],True)
 text(x+19,837,title,23,bold=True)
 text(x+19,877,body,17,colors['muted'])
 text(x+19,909,code,13,colors['muted'])
 if i<5:arrow(x+372,862,x+402,862)
text(91,981,'循环：模型 → 工具结果 → 新上下文 → 模型。策略约束允许条件和完成证据，不写死每一轮动作。',23,colors['green'])

section(60,1070,1440,520,'05','文件效果与运行状态，分别确认','COMPLETED 需要写后核验和运行提交；取消不等于回滚。')
for i,(title,body) in enumerate([
 ('PREPARED','保存操作意图'),('APPLIED','确认写入效果'),('VERIFIED','后续读取核验')]):
 x=90+i*468;rect(x,1182,430,103,'#f3f8f4')
 text(x+19,1201,title,23,colors['green'],True);text(x+19,1245,body,19)
 if i<2:arrow(x+432,1233,x+462,1233)
rect(90,1315,1377,90,'#fff7ed')
text(111,1331,'UNKNOWN：结果不确定 → 核验；禁止自动重新写入。',23,colors['orange'],True)
text(111,1372,'PREPARED 之后可能已经发生文件替换，不能仅凭账本断言未修改。',18,colors['muted'])
text(90,1433,'写已完成 + 运行提交失败',21,bold=True)
text(90,1470,'显示“文件已修改，运行结果未确认”；保留 diff 和操作引用。',20)
text(90,1524,'首版边界：独占工作区；文件与记录不是跨文件事务。',19,colors['muted'])

section(1530,1070,1010,520,'06','用不同结果验证设计','不能只演示一条成功轨迹。')
rows=[('查询 / 仅建议 / 已是最新','不发生写入'),('无资料 / 原文多处匹配','不猜测，说明缺失或要求定位'),('内容指纹冲突','保留外部修改，不覆盖'),('越界目标','写派发前拒绝'),('写后异常 / 写后取消','保留修改事实，不自动重试或回滚')]
for i,(title,body) in enumerate(rows):
 y=1180+i*73
 text(1557,y,title,20,bold=True);text(1557,y+33,body,17,colors['muted'])

rect(60,1620,2480,180,'#eaf3ee')
text(87,1648,'交付与边界',24,colors['green'],True)
text(87,1694,'详细设计 + 交互网页 + 独立画布 / Excalidraw 源文件。网页所有文件变化都在浏览器内存中。',23)
text(87,1742,'后续 Java 实施：先确认写效果与版本协议，再扩展内核、实现业务工具、接真实模型并验收；本轮不改框架。',20,colors['muted'])

svgdoc=f'''<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" role="img" aria-label="依赖文档维护智能体设计画布"><defs><marker id="arrow" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path d="M0 0 L8 4 L0 8" fill="none" stroke="#80a79a"/></marker></defs><rect width="{W}" height="{H}" fill="#f2f5f2"/><g font-family="-apple-system,BlinkMacSystemFont,PingFang SC,Microsoft YaHei,sans-serif">{''.join(svg)}</g></svg>'''
(root/'canvas.svg').write_text(svgdoc)
(root/'canvas.excalidraw').write_text(json.dumps({'type':'excalidraw','version':2,'source':'Nebula document maintenance design','elements':elements,'appState':{'viewBackgroundColor':'#f2f5f2','gridSize':None},'files':{}},ensure_ascii=False,indent=2))
canvashtml='''<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>依赖文档维护智能体 · 设计画布</title><style>*{box-sizing:border-box}body{margin:0;font:13px -apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif;color:#203b3d;background:#e9eeea}header{min-height:68px;background:#fff;display:flex;align-items:center;gap:10px;padding:12px 24px;border-bottom:1px solid #d7e4dd;position:relative;z-index:2;flex-wrap:wrap}header strong{margin-right:auto}button,a{font:inherit;color:#256c5c;background:#f4f8f5;border:1px solid #d7e4dd;border-radius:6px;padding:8px 12px;text-decoration:none;cursor:pointer}button:hover,a:hover{background:#e5f0e9}#viewport{position:relative;overflow:hidden;cursor:grab;touch-action:none;user-select:none;-webkit-user-select:none}#viewport.dragging{cursor:grabbing}#board{position:absolute;transform-origin:0 0;pointer-events:none;box-shadow:0 8px 70px #244f3320}#board svg{display:block}#help{position:fixed;bottom:19px;left:24px;background:#ffffffeb;border:1px solid #d7e4dd;border-radius:7px;padding:10px 16px;color:#678171;pointer-events:none;font-size:12px}#zoom{min-width:44px;text-align:center}button:focus-visible,a:focus-visible{outline:3px solid #79b9a5;outline-offset:2px}@media(max-width:750px){header{padding:10px;gap:7px}header strong{width:100%;font-size:13px}button,a{font-size:11px;padding:7px}#help{left:10px;bottom:10px;font-size:10px;max-width:92vw}}</style></head><body><header><strong>依赖文档维护智能体 / 设计画布 · 模拟</strong><button id="out" aria-label="缩小">−</button><span id="zoom">100%</span><button id="in" aria-label="放大">+</button><button id="fit">适应窗口</button><button id="flow">执行流程</button><button id="effects">写入与异常</button><a href="canvas.svg" download>SVG</a><a href="canvas.excalidraw" download>Excalidraw 源文件</a><a href="index.html">交互原型</a></header><div id="viewport" tabindex="0" aria-label="可拖动画布，使用加减缩放、方向键移动、0适应窗口"><div id="board">SVG_CONTENT</div></div><div id="help">拖动平移 · 滚轮缩放 · 0 适应窗口 · Excalidraw 文件可在编辑器中打开并编辑节点</div><script>const viewport=document.getElementById('viewport'),board=document.getElementById('board');let scale=.5,x=30,y=30,drag=null;function render(){board.style.transform=`translate(${x}px,${y}px) scale(${scale})`;document.getElementById('zoom').textContent=Math.round(scale*100)+'%';}function zoom(next,cx=viewport.clientWidth/2,cy=viewport.clientHeight/2){next=Math.max(.08,Math.min(2.5,next));const ratio=next/scale;x=cx-(cx-x)*ratio;y=cy-(cy-y)*ratio;scale=next;render();}function focusRect(rx,ry,rw,rh){scale=Math.min((viewport.clientWidth-50)/rw,(viewport.clientHeight-60)/rh);x=(viewport.clientWidth-rw*scale)/2-rx*scale;y=(viewport.clientHeight-rh*scale)/2-ry*scale;render();}function fit(){focusRect(0,0,2600,1860);}function resize(){viewport.style.height=Math.max(150,window.innerHeight-document.querySelector('header').offsetHeight)+'px';fit();}document.getElementById('in').onclick=()=>zoom(scale*1.2);document.getElementById('out').onclick=()=>zoom(scale/1.2);document.getElementById('fit').onclick=fit;document.getElementById('flow').onclick=()=>focusRect(60,660,2480,380);document.getElementById('effects').onclick=()=>focusRect(60,1070,2480,520);viewport.addEventListener('wheel',e=>{e.preventDefault();const r=viewport.getBoundingClientRect();zoom(scale*Math.exp(-e.deltaY*.001),e.clientX-r.left,e.clientY-r.top);},{passive:false});viewport.addEventListener('pointerdown',e=>{if(e.button!==0)return;e.preventDefault();drag={x:e.clientX,y:e.clientY,ox:x,oy:y};viewport.setPointerCapture(e.pointerId);viewport.classList.add('dragging');});viewport.addEventListener('pointermove',e=>{if(!drag)return;x=drag.ox+e.clientX-drag.x;y=drag.oy+e.clientY-drag.y;render();});function stop(){drag=null;viewport.classList.remove('dragging');}viewport.addEventListener('pointerup',stop);viewport.addEventListener('pointercancel',stop);viewport.addEventListener('keydown',e=>{if(e.key==='+'||e.key==='=')zoom(scale*1.2);if(e.key==='-')zoom(scale/1.2);if(e.key==='0')fit();if(['ArrowUp','ArrowDown','ArrowLeft','ArrowRight'].includes(e.key)){e.preventDefault();x+=e.key==='ArrowLeft'?40:e.key==='ArrowRight'?-40:0;y+=e.key==='ArrowUp'?40:e.key==='ArrowDown'?-40:0;render();}});window.addEventListener('resize',resize);resize();</script></body></html>'''
(root/'canvas.html').write_text(canvashtml.replace('SVG_CONTENT',svgdoc))
print(f'Created canvas.svg / canvas.excalidraw ({len(elements)} editable elements) / canvas.html')
