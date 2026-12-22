"""Самодостаточная локальная страница. Аудио читается только по нажатию."""
import json
import os
from datetime import datetime


def render(folder, items, stats, confirmed):
    data = []
    for source, ident, start, cid, path, spans in sorted(items,key=lambda i:-i[2]):
        stamp = datetime.fromtimestamp(start)
        for a,b in spans:
            data.append([stamp.strftime('%d.%m.%Y'), source, cid, path.as_uri(), a, b,
                         datetime.fromtimestamp(start+a).strftime('%H:%M:%S'),
                         datetime.fromtimestamp(start+b).strftime('%H:%M:%S')])
    counts = dict(stats, hits=len(data), confirmed=confirmed,
                  at=datetime.now().strftime('%d.%m.%Y в %H:%M'))
    template = r"""<!doctype html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>УЗЕЛ · Голос</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#f3f5f2;color:#182b30;font:16px/1.5 "Segoe UI",sans-serif}
main{width:min(920px,94%);margin:38px auto}h1{font-size:clamp(26px,4vw,36px);line-height:1.15;margin:12px 0}
small{color:#48605b;font-size:14px}.brand{letter-spacing:2px;color:#186252;font-weight:bold;font-size:13px}
nav,.row,.listen{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
nav{margin:14px 0}button,select{cursor:pointer;border:1px solid #c8d8d3;border-radius:10px;background:white;color:#163f38;padding:10px 15px;font:inherit}
button:hover,button.active{background:#116152;color:white}button:focus-visible,select:focus-visible{outline:3px solid #ea966b}
.listen{position:sticky;top:0;background:#fff;border:1px solid #bccfc5;padding:12px;border-radius:14px;box-shadow:0 6px 12px #163f380b}
audio{max-width:100%;height:43px;flex:1;min-width:220px}
.row{border-bottom:1px solid #d5dfd9;padding:12px 0;justify-content:space-between;font-variant-numeric:tabular-nums}
.info{flex:1;min-width:155px}.time{font-weight:600;min-width:157px}.tip{background:#fff5d8;border-radius:12px;padding:12px 16px}
#summary{margin-top:20px}a{color:#0e6252}#more{margin-top:16px}
</style><main><div class="brand">УЗЕЛ &nbsp; / &nbsp; ГОЛОС</div>
<h1 id="title"></h1><small id="date"></small><p class="tip" id="tip"></p>
<nav id="samples" aria-label="Образцы голоса"></nav>
<p>Интервалы примерные. Внутри может быть слышен собеседник. Короткие ответы и неуверенные совпадения пропущены. После удаления исходного звука по сроку хранения прослушивание недоступно. Время местное.</p>
<div id="summary"></div>
<nav><select id="type" aria-label="Источник"><option value="">Все записи</option><option value="call">Звонки</option><option value="pendant">Кулон</option></select>
<select id="day" aria-label="Дата"><option value="">Все дни</option></select><strong id="number"></strong></nav>
<section class="listen"><span id="state">Выберите интервал</span><audio id="audio" controls preload="none"></audio></section>
<div id="list"></div><button id="more" hidden>Ещё интервалы</button>
<script>
const rows=__ROWS__, s=__COUNTS__, $=id=>document.getElementById(id);
$('title').textContent=s.confirmed?'Где я говорю':'Где звучит похожий голос';
$('date').textContent='Обновлено '+s.at;
$('tip').textContent=s.confirmed?'Образец подтверждён. Совпадения определяет модель, возможны ошибки.':'Образец пока не подтверждён. Эти фрагменты не подписаны именем владельца.';
$('summary').textContent='Проверено звонков — '+s.call+', записей кулона — '+s.pendant+'. Осталось — '+s.skipped+'. Короче 4,5 с — '+s.short+'. Ошибок — '+s.error+'.';
for(const d of new Set(rows.map(r=>r[0]))) $('day').add(new Option(d,d));
const a=$('audio');let end=0,chosen=null,filtered=[],n=0;
a.ontimeupdate=()=>{if(end && a.currentTime>=end) a.pause()};
a.onerror=()=>{$('state').textContent='Запись уже недоступна на диске'};
function play(r,button){
  a.pause();if(chosen)chosen.classList.remove('active');chosen=button;button.classList.add('active');
  $('state').textContent=r[6]+' – '+r[7]; end=r[5];
  if(a.src!==r[3])a.src=r[3];
  a.currentTime=r[4];a.play().catch(e=>{if(e.name!=='AbortError')$('state').textContent='Не удалось открыть запись'});
}
function add(parent,tag,cls,txt){let x=document.createElement(tag);x.className=cls;x.textContent=txt;parent.appendChild(x);return x}
if(!s.confirmed){
 for(const [name,url] of __SAMPLES__){
  const btn=add($('samples'),'button','','▶  '+name);
  btn.onclick=()=>{
   a.pause();if(chosen)chosen.classList.remove('active');chosen=btn;chosen.classList.add('active');
   $('state').textContent=name;end=0;a.src=url;a.play().catch(e=>{if(e.name!=='AbortError')$('state').textContent='Не удалось открыть образец'})
  }
 }
}
function more(){
 for(const r of filtered.slice(n,n+60)){
  let box=add($('list'),'div','row','');
  add(box,'div','time',r[6]+' – '+r[7]);
  let t=add(box,'div','info',(r[1]==='call'?'Звонок':'Кулон')+(r[2]?' № '+r[2]:''));
  add(t,'small','',' · '+r[0]);let b=add(box,'button','','▶  '+(r[5]-r[4]).toFixed(1).replace('.',',')+' с');b.onclick=()=>play(r,b);
 }
 n+=60;$('more').hidden=n>=filtered.length;
}
function update(){
 filtered=rows.filter(r=>(!$('day').value||$('day').value===r[0])&&(!$('type').value||$('type').value===r[1]));
 $('list').replaceChildren();n=0;$('number').textContent='Интервалов — '+filtered.length;more()
}
$('type').onchange=$('day').onchange=update;$('more').onclick=more;update()
</script></main></html>"""
    page = template.replace('__ROWS__',json.dumps(data,ensure_ascii=False).replace('<',r'\u003c'))
    samples = [(label,(folder / name).as_uri()) for label,name in (
        ("Образец из звонков","Проверка — звонки.wav"),
        ("Образец с кулона","Проверка — кулон.wav")) if (folder/name).is_file()]
    page = page.replace('__SAMPLES__',json.dumps(samples,ensure_ascii=False))
    page = page.replace('__COUNTS__',json.dumps(counts,ensure_ascii=False))
    tmp = folder / f'.report-{os.getpid()}.tmp'
    tmp.write_text(page,encoding='utf-8')
    tmp.replace(folder / 'Где я говорю.html')
