// Optional source for the three original headers. Requires playwright-core and Chrome.
const { chromium } = require('playwright-core');
const fs = require('node:fs');
const path = require('node:path');

function artwork(style) {
  const c=document.createElement('canvas'),s=4,w=400,h=320;
  c.width=w*s;c.height=h*s;
  const g=c.getContext('2d');g.scale(s,s);
  let seed=5246874;
  const r=()=>((seed=(1664525*seed+1013904223)>>>0)/4294967296);
  function poly(points,color,stroke=0){
    g.beginPath();for(const [x,y] of points)g.lineTo(x,y);
    if(stroke){g.lineWidth=stroke;g.strokeStyle=color;g.stroke()}
    else { g.fillStyle=color;g.fill() }
  }
  const rect=(x,y,a,b,color)=>{g.fillStyle=color;g.fillRect(x,y,a,b)};
  const disc=(x,y,a,color)=>{g.fillStyle=color;g.beginPath();g.arc(x,y,a,0,Math.PI*2);g.fill()};
  const line=(x,y,X,Y,col,n=.6)=>poly([[x,y],[X,Y]],col,n);
  function fade(a,b,y,Y){
    const q=g.createLinearGradient(0,y,0,Y);q.addColorStop(0,a);q.addColorStop(1,b);return q
  }
  function wheat(x,y,q,ink){
    line(x,y,x,y-q,ink,q*.035);
    for(let i=1;i<10;i++){
      const k=q*i/10,m=y-q+k;
      for(const d of [-1,1])poly([[x,m-k*.28],[x+d*k*(.12+r()*.15),m+k*.12],[x,m]],ink)
    }
  }
  function ridge(y,col,phase,steep=0,trees=0,treesCol=col){
    const path=[];
    for(let x=-5;x<=405;x++){
      const u=x/400;
      const p=y+steep*(.5-u)+Math.sin(phase+u*8)*12+Math.sin(phase*2.1+u*21)*7+Math.sin(phase+u*41)*3+Math.sin(x*.32)*1.3+r()*1.6;
      path.push([x,p]);
      if(trees&&r()<.72)wheat(x,p+2,trees*(.3+r()*.85),treesCol)
    }
    poly([...path,[410,330],[-10,330]],col);return path
  }
  function pines(x,y,scale,ink){
    g.save();g.translate(x,y);g.scale(scale,scale);
    poly([[-1,0],[.2,-17],[-3.5,-27],[1,-43],[1,-54],[2,-43],[-1,-27],[3.7,-18],[2.4,0]],ink);
    for(let i=0;i<12;i++){
      const z=i/12,dx=(i%2?-1:1)*(13+10*r())*z,dy=-53+31*z;
      poly([[1,dy+2],[dx*.6,dy+3],[dx,dy-3]],ink,1.1);
      for(let j=0;j<135;j++){
        const a=r()*6.28,t=r()**.35;
        disc(dx+Math.sin(a)*t*(5+z*6),dy-4+Math.cos(a)*t*3,.3+r()*.92,ink)
      }
    }
    g.restore()
  }
  function tower(x,y,t){
    g.save();g.translate(x,y);g.scale(t,t);
    const k='#1b4543',d='#37605a';
    rect(-.55,-65,1.1,12,k);disc(0,-62,1.1,k);
    for(let i=4;i>=0;i--){
      const z=-44+i*10,b=7+i*1.2;
      rect(-b,z,2*b,11,d);rect(0,z,b,11,k);
      rect(-b,z+3,b*2,5,'#dcc096');
      for(let j=-3;j<=3;j++)rect(j*b/3-1,z+3,1.8,6,k);
      rect(-b-2,z+8,b*2+4,1.4,'#793f2e');
      for(let a=-b-2;a<b+3;a+=2.1)rect(a,z+6.5,.55,2.8,k);
      const l=b+5;
      poly([[-l-1,z-3],[-l+2,z-.8],[-b*.7,z-2],[0,z-(i?5:12)],[b*.7,z-2],[l-2,z-.8],[l+1,z-3],[l-1,z+1],[b*.8,z+2],[-b*.8,z+2],[-l+1,z+1]],k);
      line(-b,z+1,b,z+1,'#8eaa91',.45);
    }
    g.restore()
  }
  if(style==='pine'){
    rect(0,0,w,h,fade('#f4f2e4','#eee7cc',0,163));
    disc(248,78,19,'#d86b47');
    for(let i=0;i<90;i++)rect(195+r()*105,76+r()*22,r()*50,.15+r()*.9,'#fff3d83f');
    ridge(120,fade('#9fbdb2','#e7e5cb',63,149),1,88);
    ridge(138,fade('#638b80','#d3ddc4',87,174),3.4,76);
    ridge(142,fade('#779f96','#efe8cf',110,174),8.1,-42,3,'#85aaa1');
    rect(0,146,400,170,fade('#f2edda00','#f2edda',146,182));
    for(let i=0;i<210;i++)rect(r()*400,157+r()*45,r()*16,.5,'#4e8e8b44');
    tower(315,126,.96);
    for (let i=0;i<64;i++) {
      const x=265+145*r(),y=128+Math.sin(x*.052)*9+8*r();
      wheat(x,y+6,8+r()*18,'#436f63');
    }
    ridge(179,fade('#235451','#b0c5a6',115,193),2,128,8,'#38665c');
    pines(400,167,1.6,'#163f3b');pines(365,162,1.01,'#254840');pines(9,187,1.23,'#28574b');
    for(let i=0;i<6;i++){
      const x=169+r()*52,y=82+r()*28,b=r()*2+2;
      poly([[x-b,y-b*.35],[x-b*.4,y-b*.3],[x,y+.8],[x+b*.3,y-.5],[x+b,y-1.8]],'#365854',.66)
    }
    ridge(206,fade('#2f655c','#97a393',190,310),3.5,-45,17,'#315c55');
    ridge(243,fade('#163e3c','#537469',219,327),6.1,40,23,'#204741');
  } else if(style==='stars'){
    rect(0,0,w,h,fade('#101c34','#415b80',0,127));
    rect(0,121,400,200,fade('#415b80','#bf8972',121,199));
    for(let i=0;i<780;i++){
      let x=r()*400,y=r()*169;if(x<175&&y<92)continue;
      disc(x,y,.18+r()**4*.7,'#ffe7bdb2');
      if(i%57===1){line(x-2,y,x+2,y,'#ebebcc');line(x,y-2,x,y+2,'#ebebcc')}
    }
    for(const pts of [[[195,50],[215,38],[234,41],[245,32],[264,52],[287,45],[276,24],[245,32]],[[41,131],[92,114],[124,119],[150,99],[174,113],[138,146],[124,119]]]){
      poly(pts,'#edd79d8f',.55);
      for(const [x,y] of pts){disc(x,y,1.5,'#f6e2ad');disc(x,y,.65,'white')}
    }
    g.save();g.beginPath();g.arc(258,96,23,0,Math.PI*2);g.arc(266,88,21,0,Math.PI*2);g.clip('evenodd');disc(258,96,23,'#ffdc92');g.restore();
    for(let i=0;i<4;i++){g.beginPath();g.ellipse(330,122,101+i*30,82+i*27,-.15,0,Math.PI*2);g.strokeStyle='#f1c68c66';g.lineWidth=.44;g.stroke()}
    ridge(178,'#405675',3,45);ridge(194,'#243956',1.1,-50,9,'#314665');
    const k='#182436';
    rect(285,117,101,52,k);rect(306,97,49,48,'#223554');
    disc(330,98,24,'#edbd7a');disc(335,99,22,'#284463');rect(305,98,51,19,k);
    poly([[303,98],[318,76],[328,73],[325,98]],'#121d2d');rect(303,97,55,3,'#f3cb8c');
    for(let i=0;i<7;i++){rect(309+i*6.7,105,3.6,7,i%3?'#f7c46b':'#604e46');rect(292+i*13,122,8,6,'#efb569')}
    g.save();g.translate(325,86);g.rotate(.58);rect(-45,-3,42,6,k);rect(-47,-5,4,10,'#e8b772');g.restore();
    ridge(181,'#15263d',3.3,79,6,k);ridge(216,'#0f1c2d',1,15,30,'#112238');
    for(let i=0;i<28;i++)wheat(356+61*r(),181,40+r()*57,'#101e2f')
  } else {
    rect(0,0,w,h,'#f8efd9');
    disc(237,94,31,'#f3ae33');
    for(const [x,y,b] of [[109,112,111],[258,66,24],[160,119,100],[26,136,140],[345,74,68]]){
      poly([[x,y],[x+7,y-4],[x+b*.4,y-4],[x+b*.53,y-9],[x+b*.78,y-9],[x+b,y]],'#fffbef')
    }
    ridge(156,'#eeaf6a',4,48);ridge(179,'#d88059',1.2,-21);
    function block(x,y,b,n,side,front){
      rect(x,y,b,200,front);rect(x+b,y,b*.4,200,side);
      rect(x-2,y,b*1.4+4,3,'#933e35');
      for(let i=0;i<n;i++){
        const a=b/n,X=x+(i+.5)*a;
        disc(X,y+16,a*.29,side);rect(X-a*.29,y+16,a*.58,22,side);
        rect(X-a*.29,y+16,a*.1,22,'#522e32');
      }
    }
    block(214,130,48,4,'#bb4632','#f5bb62');
    block(256,104,48,4,'#8d342c','#e7663b');
    disc(331,95,27,'#b34535');disc(326,96,24,'#df6441');
    rect(328,59,6,11,'#713331');line(331,49,331,61,'#713331',1);
    block(301,93,51,4,'#91382e','#fbcd79');block(343,115,44,3,'#99382f','#ed753e');
    block(235,148,102,5,'#372c31','#ed8c49');
    for(const [x,y] of [[385,107],[283,126],[358,140],[72,154],[60,148],[16,135]]){
      g.beginPath();g.ellipse(x,y+51,7,71,0,0,2*Math.PI);g.fillStyle='#23524b';g.fill()
    }
    ridge(212,'#45756a',2.2,24);ridge(252,'#193d42',4.3,22)
  }
  const img=g.getImageData(0,0,w*s,h*s);
  for(let i=0;i<img.data.length;i+=4){
    let z=(r()+r()+r()-1.5)*20;
    if(r()>.995)z+=r()*59;
    for(let j=0;j<3;j++)img.data[i+j]+=z
  }
  g.putImageData(img,0,0);
  return c.toDataURL('image/webp',.936)
}


async function render() {
  const browser = await chromium.launch({ channel: 'chrome' });
  try {
    const page = await browser.newPage();
    for (const id of ['pine','stars','city']) {
      const url = await page.evaluate(artwork, id);
      fs.writeFileSync(path.join(__dirname, id + '.webp'), Buffer.from(url.split(',')[1], 'base64'));
    }
  } finally {
    await browser.close();
  }
}
render().catch(error => { console.error(error); process.exitCode = 1; });
