const themes = [
  ['original','原色','阅读记录','1','第 12 页'],
  ['proof','校样','修订本','﹏','校样 12'],
  ['quest','河谷远征','河谷勘察图志','◆','地图标记 12'],
  ['pixel','掌机存档','存档槽 01','▣','存档 12'],
];
const nav = document.querySelector('nav');
function coverArt(key) {
  const c=document.getElementById('cover-art').getContext('2d');
  c.clearRect(0,0,170,150);
  function stroke(points,color,width=1){c.beginPath(); points.forEach(([x,y],i)=>i?c.lineTo(x,y):c.moveTo(x,y));c.strokeStyle=color;c.lineWidth=width;c.stroke()}
  if(key==='pixel'){
    const tiles=['............................','.....................yy.....','....................yyyy....','........aa.......aa..yy.....','.......aaaa.....aaaa........','......aaaaaa...aaaaaa.......','.....aaaaaaaa.aaaaaaaa......','....aaaggaaaaaaaaaaagga.....','..aaaaaggggaaaagggggggaaaaa.','gggggggggggggggggggggggggggg','.......bb...................','bbbbb...bbbbbbb.....bbbbbbbb','....bbbbbb....bbbbbbb.......'];
    const inks={a:'#687f92',g:'#99caad',y:'#f6cb68',b:'#79bfc6'};
    tiles.forEach((line,y)=>[...line].forEach((tile,x)=>{if(inks[tile]){c.fillStyle=inks[tile];c.fillRect(x*6,20+y*7,6,7)}}));
  }else if(key==='review'){
    c.lineJoin='round'; stroke([[46,0],[46,148]],'#89d8b4',3);stroke([[46,28],[85,51],[85,85],[46,111]],'#c397dc',3);
    for(const [x,y] of [[46,28],[85,60],[46,111]]){c.fillStyle='#182735';c.strokeStyle='#add9d2';c.lineWidth=3;c.beginPath();c.arc(x,y,7,0,7);c.fill();c.stroke()}
  }else{
    for(let i=0;i<12;i++){let pts=[];for(let y=0;y<=155;y+=3){pts.push([i*12+13*Math.sin(y/27+i*.35)+16*Math.sin(y/49),y])}stroke(pts,key==='quest'?'#769282':'#8499a5')}
    if(key==='quest'){c.setLineDash([3,4]);stroke([[38,113],[56,89],[99,82],[112,52],[91,33]],'#f3ce80',3);c.setLineDash([]);c.fillStyle='#f3ce80';c.beginPath();c.moveTo(92,20);c.lineTo(99,29);c.lineTo(92,38);c.lineTo(85,29);c.closePath();c.fill()}
  }
}
function applyTheme(theme){
 const [key,name,edition,pin,pageLabel]=theme;
 document.body.dataset.mode=key;
 document.querySelector('#edition').textContent=edition;
 document.querySelector('.bubble').textContent=pin;
 document.querySelector('#reader .tools span').textContent=pageLabel+' / 36';
 document.querySelector('#library .cont').firstChild.textContent=key==='pixel'?'读取存档 ': '继续阅读 ';
 document.querySelector('.end').textContent=name+'　｜　河岸步道设计手记';
 for(const button of nav.children)button.setAttribute('aria-pressed',String(button.dataset.mode===key));
 coverArt(key);
}
for(const theme of themes){const b=document.createElement('button');b.textContent=theme[1];b.dataset.mode=theme[0];b.onclick=()=>applyTheme(theme);nav.append(b)}
applyTheme(themes.find(t=>t[0]===new URLSearchParams(location.search).get('mode')) || themes[2]);