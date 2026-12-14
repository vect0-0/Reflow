const root=document.querySelector('#app');
const main=root.querySelector('main');
const nav=root.querySelector('nav');
const dialog=root.querySelector('dialog');
const skins={pine:'松间',stars:'星台',city:'晴窗'};
const defaults={skin:'pine',name:'研码文库',simple:false};
const storeKey='yuegou.shelf.preview.2';
const papers=[
  ['向量检索系统设计','PDF','向量检索',42,68,'在给定延迟预算下，检索质量由数据分布、索引结构和搜索策略共同决定。选择参数时需要同时考虑内存占用与尾部延迟。'],
  ['深度学习','PDF','机器学习',76,328,'多层网络将数据表示成一组逐渐抽象的特征。不同层级的表示可以用来描述局部结构及全局关系。'],
  ['计算机网络','PDF','分布式系统',126,360,'分层设计把传输细节与应用语义分开。上层应用只依赖稳定的服务接口。'],
  ['图索引的构建与优化','PDF','向量检索',12,26,'图索引把样本之间的相似关系表示为连接。构图时保留更多邻居，有利于提高搜索质量。'],
  ['Kotlin 协程实践','MD','Android 开发',0,0,'结构化并发约束了任务的生命周期。协程作用域取消时，挂起中的子任务也收到取消通知。'],
  ['HNSW 参数调优指南','URL','向量检索',0,0,'https://github.com/nmslib/hnswlib/blob/master/ALGO_PARAMS.md'],
  ['实验记录 12.08','TXT','',0,0,'固定批大小，记录三次运行的中位数。下一轮需要补充低内存环境下的对照实验。'],
  ['大模型推理性能分析','PDF','',0,14,'解码阶段需要反复读取模型参数和缓存。显存带宽会影响每个请求的输出速度。'],
  ['分布式一致性读书札记','MD','分布式系统',0,0,'在故障发生时，系统能为并发读写提供怎样的顺序保证？']
].map(([title,type,topic,page,total,sample],id)=>({title,type,groups:topic?[topic]:[],page,total,sample,id}));
const notes=[
  [0,7,'复现实验时把候选集设为 64 和 128，对比延迟与召回率。','召回率的提升逐渐趋于平缓。'],
  [3,12,'核对原始论文中构图参数的取值。','构图时保留更多邻居，有利于提高搜索质量。'],
  [2,26,'整理传输协议的边界。','上层应用只依赖稳定的服务接口。']
];
const topics=[...new Set(papers.flatMap(p=>p.groups).filter(Boolean))];
const favorites=new Set([0,3,4]);
const icon=(name,size=22)=>`<svg width="${size}" height="${size}" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><use href="#${name}" width="${size}" height="${size}"/></svg>`;
const tool=(action,name,label)=>`<button class="icon" title="${label}" aria-label="${label}" data-act="${action}">${icon(name)}</button>`;
const search=tool('search','search','搜索馆藏');
const back=tool('back','arrow-left','返回');
const paint=tool('palette','palette','装扮文库');
const empty=text=>`<p class="empty">${text}</p>`;
const segments=new Intl.Segmenter('zh',{granularity:'grapheme'});
const length=t=>Array.from(segments.segment(t)).length;
const validName=t=>length(t)<=12 && /[^\p{C}\p{Z}\p{M}]/u.test(t);
function escapeText(value){
  const span=document.createElement('span');
  span.textContent=value;
  return span.innerHTML.replaceAll('"','&quot;')
}
let saved={...defaults};
try {
  const last=JSON.parse(localStorage.getItem(storeKey));
  if(last && Object.hasOwn(skins,last.skin) && typeof last.name==='string' && validName(last.name)){
    saved=last;
    if(!last.customName && last.name==='半山书房')saved.name=defaults.name
  }
} catch { /* A local file can be opened without browser storage. */ }
let screen='home',filter=0,order=0,subject=-1,trial,returnY=0;
function appearance(value){
  root.dataset.skin=value.skin;
  root.classList.toggle('simple',value.simple);
  const title=main.querySelector('.name');
  if(title){
    title.textContent=value.name;
    title.title=value.name;
    title.classList.toggle('compact',length(value.name)>4)
  }
}
function shelf(){
  return `<div class="panorama"><header>
    <div class="grow"><div class="heading"><h1 class="name"></h1><span class="stamp" aria-hidden="true">藏<br>书</span></div></div>
    <div class="tools">${search}${paint}</div></header>
    <div class="shelf">${papers.slice(0,3).map(p=>`<button data-act="read:${p.id}" title="继续阅读《${p.title}》"><img src="books/${p.id+1}.webp" alt="${p.title}"></button>`).join('')}</div>
    </div><div class="ledge"></div><div class="places">${papers.slice(0,3).map(p=>`<button class="place" data-act="options:${p.id}" title="管理《${p.title}》">${p.page} / ${p.total} 页<span><i style="width:${100*p.page/p.total}%"></i></span></button>`).join('')}</div>`
}
function row(p){
  const info=p.type==='URL'?`仅链接 · ${new URL(p.sample).hostname} ${icon('arrow-up-right',14)}`:[escapeText(p.groups.join('、'))||'未分类',p.page?`第 ${p.page} / ${p.total} 页`:'未读'].join(' · ');
  return `<div class="row"><button class="doc" data-act="read:${p.id}">
    <span class="badge" data-type="${p.type}">${icon(({URL:'link-2',PDF:'file-text',TXT:'scroll-text',MD:'file-code'})[p.type],20)}${p.type==='URL'?'':p.type}</span>
    <div class="grow"><h3>${escapeText(p.title)}</h3><div class="sub">${info}</div></div>
    </button>${tool('options:'+p.id,'ellipsis-vertical',escapeText(p.title)+'的更多操作')}</div>`
}
function library(){
  const tabs=['全部','未分类','收藏'];
  const head=filter||order?`<header>${back}<h1 class="grow">馆藏</h1>${search}${paint}</header>`:shelf();
  const list=papers.filter(p=>filter===1?!p.groups.length:filter===2?favorites.has(p.id):order||p.id>2);
  if(order===1)list.reverse();
  if(order===2)list.sort((a,b)=>a.title.localeCompare(b.title,'zh'));
  return head+`<div class="tabs">${tabs.map((t,i)=>`<button class="${i===filter?'current':''}" aria-pressed="${i===filter}" data-act="filter:${i}">${t}</button>`).join('')}<div class="grow"></div>${tool('sort','arrow-down-wide-narrow','排序')}</div>`+(list.map(row).join('')||empty('暂无资料'))
}
function categories(){
  const books=topics.map((name,i)=>{
    const count=papers.filter(p=>p.groups.includes(name)).length;
    return `<button class="volume${length(name)>6?' long':''}" data-act="topic:${i}" style="--cover:hsl(${[166,216,10,277,34,191][i%6]} 53% ${i%2?33:27}%)">
      <strong>${escapeText(name)}</strong><span>${count} 份资料</span>
      <canvas aria-hidden="true" width="420" height="285"></canvas></button>`
  });
  let shelves='';
  for(let i=0;i<books.length;i+=2){
    shelves+='<div class="volumes">'+books.slice(i,i+2).join('')+'</div><div class="ledge"></div>'
  }
  return `<header><h1 class="grow">分类</h1>${search}${paint}</header>
    <button class="unfiled line" data-act="unfiled">${icon('folder-open')}<strong class="grow">未分类</strong>
    <span class="sub">${papers.filter(p=>!p.groups.length).length} 份资料</span>${icon('chevron-right',18)}</button>${shelves}`
}
function drawCover(canvas,i){
  const ctx=canvas.getContext('2d');
  ctx.scale(3,3);
  ctx.lineWidth=.65;
  ctx.strokeStyle='#fff5ccaa';
  ctx.fillStyle='#ffd37d';
  const line=(x,y,u,v)=>{ctx.beginPath();ctx.moveTo(x,y);ctx.lineTo(u,v);ctx.stroke()};
  const dot=(x,y,r)=>{ctx.beginPath();ctx.arc(x,y,r,0,Math.PI*2);ctx.fill()};
  if(i%4===0){
    for(let n=0;n<27;n++){
      ctx.beginPath();
      ctx.moveTo(-2,30+n*2.4);
      ctx.bezierCurveTo(45,132-n*2,92,4-n*.6,145,14+n*3.1);
      ctx.stroke()
    }
  }else if(i%4===1){
    for(let k=0;k<4;k++){
      for(let n=0;n<5;n++){
        const y=18+n*15+(k%2)*6;
        if(k<3)for(let j=0;j<5;j++)line(23+k*34,y,57+k*34,18+j*15+((k+1)%2)*6);
        dot(23+k*34,y,2.7)
      }
    }
  }else if(i%4===2){
    for(const [x,y] of [[72,26],[43,44],[101,44],[72,62]]){
      ctx.beginPath();
      for(const [dx,dy] of [[0,-13],[20,-2],[20,20],[0,31],[-20,20],[-20,-2],[0,-13]])ctx.lineTo(x+dx,y+dy);
      ctx.fillStyle=canvas.parentElement.style.getPropertyValue('--cover');
      ctx.fill();ctx.stroke();
      line(x,y+9,x,y+31);line(x-20,y-2,x,y+9);line(x+20,y-2,x,y+9);
      ctx.fillStyle='#ffda95';dot(x,y+9,2)
    }
  }else{
    for(let n=0;n<4;n++){
      ctx.translate(72,50);ctx.rotate(Math.PI/2);ctx.translate(-72,-50);
      for(let j=0;j<6;j++){
        const x=57+j*6;
        line(x,30,x,23-j);line(x,23-j,x+9,14-j);dot(x+9,14-j,1.5)
      }
      ctx.strokeRect(52,30,40,40)
    }
    ctx.font='bold 15px monospace';ctx.fillText('</>',58,55)
  }
}
function render(y=0){
  nav.hidden=false;
  nav.innerHTML=['书架','分类','笔记'].map((n,i)=>`<button class="navitem" data-act="nav:${i}" ${screen===['home','topics','notes'][i]?'aria-current="page"':''}><i>${icon(['library-big','folders','notebook-pen'][i])}</i>${n}</button>`).join('')+(screen==='topics'?tool(subject<0?'create':'members','plus',subject<0?'新建分类':'添加资料'):tool('collect','plus','收集资料'));
  if(screen==='home')main.innerHTML=library();
  if(screen==='topics')main.innerHTML=subject<0?
    categories():
    `<header class="back">${back}<h1 class="grow">${escapeText(topics[subject])}</h1>${paint}</header>`+(papers.filter(p=>p.groups.includes(topics[subject])).map(row).join('')||empty('暂无资料'));
  if(screen==='notes')main.innerHTML=`<header><h1 class="grow">笔记</h1>${search}${paint}</header>`+notes.map(([id,page,text],i)=>`<button class="note" data-act="note:${i}"><span class="sub">${papers[id].title} · PDF 第 ${page} 页</span><p>${text}</p><strong>查看原文 ›</strong></button>`).join('');
  main.querySelectorAll('.volume canvas').forEach(drawCover);
  main.scrollTop=y;
  appearance(saved)
}
function panel(title,html){
  dialog.innerHTML=`<div class="sheetbar"><h2 class="grow" id="panel-title">${escapeText(title)}</h2>${tool('close','x','关闭')}</div>`+html;
  if(!dialog.open)dialog.showModal();
  dialog.scrollTop=0
}
function close(){
  if(trial){trial=null;appearance(saved)}
  dialog.close()
}
function preview(){
  const input=dialog.querySelector('#title');
  const name=input.value.trim();
  const valid=validName(name);
  trial.name=valid?name:saved.name;
  trial.simple=dialog.querySelector('#simple').checked;
  dialog.querySelector('.hint').textContent=valid?'':'馆名需要 1 到 12 个字符';
  dialog.querySelector('.apply').disabled=!valid;
  dialog.querySelectorAll('.skin').forEach(el=>{
    const isActive=el.dataset.act==='skin:'+trial.skin;
    el.setAttribute('aria-pressed',String(isActive));
    el.querySelector('i').innerHTML=isActive?icon('check',22):''
  });
  appearance(trial)
}
function customize(){
  trial={...saved};
  panel('装扮文库',`<div class="swatches">${Object.entries(skins).map(([id,n])=>`<button class="skin" data-act="skin:${id}"><img src="${id}.webp" alt=""><i></i>${n}</button>`).join('')}</div>
    <label class="pair"><span class="grow">简洁模式</span><input type="checkbox" id="simple" role="switch"></label>
    <label for="title" class="sub">图书馆名称</label><input id="title" autocomplete="off"><p class="hint" role="alert"></p>
    <button data-act="apply" class="apply">应用</button>`);
  dialog.querySelector('#title').value=trial.name;
  dialog.querySelector('#simple').checked=trial.simple;
  preview()
}
function option(action,label,checked=false){
  return `<button class="pair ${checked?'selected':''}" data-act="${action}"><strong class="grow">${label}</strong>${icon(checked?'check':'chevron-right',18)}</button>`
}
function read(id,index=-1){
  close();
  const p=papers[id];
  if(p.type==='URL'){
    panel(p.title,`<p class="sub">仅链接 · ${new URL(p.sample).hostname}</p><button class="apply" data-act="external:${id}">打开原链接</button>`);return
  }
  returnY=main.scrollTop;
  const note=notes[index];
  const ref=note?`临时查阅 · 第 ${note[1]} 页 · 续读仍在第 ${p.page} 页`:p.page?`第 ${p.page} / ${p.total} 页`:'';
  nav.hidden=true;
  main.innerHTML=`<header class="back read">${back}<h1 class="grow">${p.title}</h1>${paint}</header>
    <article><small>${p.type}　${ref}</small><p>${p.sample}</p>${note?`<p><mark>${note[3]}</mark></p>`:''}</article>`;
  main.scrollTop=0
}
function goBack(){
  if(dialog.open)close();
  else if(nav.hidden){render(returnY);return}
  else{filter=0;order=0;subject=-1;render()}
}
function lookup(){
  const q=dialog.querySelector('input').value.toLowerCase().trim();
  const rows=papers.filter(p=>[p.title,...p.groups,p.type].some(v=>v.toLowerCase().includes(q))).map(row);
  if(q)notes.forEach(([id,page,text,quote],i)=>{if((text+quote).toLowerCase().includes(q)) rows.unshift(option('note:'+i,text))});
  dialog.querySelector('#results').innerHTML=rows.join('')||empty('没有匹配的馆藏')
}
dialog.addEventListener('input',e=>{
  if(trial)preview();
  if(e.target.id==='query')lookup()
});
dialog.addEventListener('cancel',e=>{e.preventDefault();close()});
dialog.addEventListener('click',e=>{if(e.target===dialog&&e.clientY<dialog.getBoundingClientRect().top)close()});
document.addEventListener('keydown',e=>{if(e.key==='Escape'&&!dialog.open)goBack()});
root.addEventListener('click',e=>{
  const el=e.target.closest('[data-act]');
  if(!el)return;
  const [action,value]=el.dataset.act.split(':');
  const id=Number(value);
  const p=papers[id];
  switch(action){
    case 'back':goBack();break;
    case 'close':close();break;
    case 'palette':customize();break;
    case 'skin':trial.skin=value;preview();break;
    case 'apply':
      trial.customName=trial.name!==defaults.name;
      try{ localStorage.setItem(storeKey,JSON.stringify(trial)) }
      catch{ dialog.querySelector('.hint').textContent='浏览器无法保存设置';break }
      saved={...trial};close();break;
    case 'filter':filter=id;render();break;
    case 'sort':panel('馆藏排序',['最近阅读','最近加入','按名称'].map((n,i)=>option('order:'+i,n,i===order)).join(''));break;
    case 'order':order=id;close();render();break;
    case 'nav':screen=['home','topics','notes'][id];subject=-1;filter=order=0;render();break;
    case 'topic':subject=id;render();break;
    case 'unfiled':screen='home';filter=1;subject=-1;render();break;
    case 'create':
      panel('新建分类','<input id="category" placeholder="分类名称" aria-label="分类名称"><div class="hint" role="alert"></div><button class="apply" data-act="createDone">新建</button>');
      dialog.querySelector('input').focus();break;
    case 'createDone':{
      const name=dialog.querySelector('#category').value.trim();
      if(!validName(name)||name==='未分类'){
        dialog.querySelector('.hint').textContent='请输入 1–12 个字符，不能使用「未分类」';break
      }
      if(!topics.includes(name))topics.push(name);
      subject=topics.indexOf(name);close();render();break
    }
    case 'members':
      panel('从书架添加',papers.map(item=>`<label class="pair"><span class="grow">${escapeText(item.title)}</span><input type="checkbox" value="${item.id}" ${item.groups.includes(topics[subject])?'checked disabled':''}></label>`).join('')+'<button class="apply" data-act="membersDone">添加</button>');break;
    case 'membersDone':
      for(const box of dialog.querySelectorAll('input:checked:enabled'))papers[box.value].groups.push(topics[subject]);
      close();render();break;
    case 'read':read(id);break;
    case 'note':read(notes[id][0],id);break;
    case 'external':window.open(p.sample,'_blank','noopener,noreferrer');close();break;
    case 'search':
      panel('搜索馆藏','<input id="query" aria-label="搜索" placeholder="题名、分类或笔记" type="search"><div id="results"></div>');
      lookup();dialog.querySelector('input').focus();break;
    case 'options':
      panel(p.title,option('read:'+id,p.type==='URL'?'查看链接':'阅读')+option('fav:'+id,favorites.has(id)?'取消收藏':'收藏')+option('assign:'+id,'管理分类'));break;
    case 'fav':if(favorites.has(id))favorites.delete(id);else favorites.add(id);close();render(main.scrollTop);break;
    case 'assign':
      panel('管理分类',topics.map((t,i)=>`<label class="pair"><span class="grow">${escapeText(t)}</span><input type="checkbox" value="${i}" ${p.groups.includes(t)?'checked':''}></label>`).join('')+`<button class="apply" data-act="saveTopics:${id}">完成</button>`);break;
    case 'saveTopics':
      p.groups=Array.from(dialog.querySelectorAll('input:checked'),c=>topics[c.value]);
      close();render(main.scrollTop);break;
    case 'collect':
      panel('收藏链接','<input id="url" type="url" placeholder="https://" aria-label="网址"><input id="urlname" placeholder="显示名（可选）" aria-label="显示名"><div role="alert" class="hint"></div><button class="apply" data-act="add">存到书架</button>');break;
    case 'add':{
      let u;
      try{u=new URL(dialog.querySelector('#url').value)}catch{}
      if(!u||!['http:','https:'].includes(u.protocol)||u.username||u.password){
        dialog.querySelector('.hint').textContent='请输入不含帐号密码的 HTTP 或 HTTPS 地址';break
      }
      const title=dialog.querySelector('#urlname').value.trim()||u.hostname;
      papers.push({title,id:papers.length,type:'URL',groups:[],sample:u.href});
      close();filter=1;screen='home';render();break
    }
  }
});
render()
