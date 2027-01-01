// InkSlate • 1536 × 864 design grid. Every measurement is in logical pixels.
'use strict';
const ink='#132f3a', muted='#47636c', green='#007966', mint='#bdf3dd',
  blue='#2356b2', red='#bd432c', gold='#ffd159', paper='#fffefb',
  line='#cbdad9', lilac='#ebe4ff', purple='#594195', white='#ffffff';
const ui='Microsoft YaHei UI, Microsoft YaHei, Noto Sans CJK SC, sans-serif';
const hand='KaiTi, STKaiti, Microsoft YaHei, sans-serif';
const math='Cambria, Times New Roman, serif';
const latin='Segoe UI, Arial, sans-serif';
const pen='Ink Free, Segoe Print, Cambria, serif';
const esc=s=>String(s).replaceAll('&','&amp;').replaceAll('<','&lt;');
const r=(x,y,w,h,c=white,rad=0,stroke='none',sw=1,more='')=>
  `<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="${rad}" fill="${c}" stroke="${stroke}" stroke-width="${sw}" ${more}/>`;
const circle=(x,y,a,c='none',b='none',w=1)=>`<circle cx="${x}" cy="${y}" r="${a}" fill="${c}" stroke="${b}" stroke-width="${w}"/>`;
const path=(d,c=ink,w=2,fill='none',more='')=>`<path d="${d}" stroke="${c}" stroke-width="${w}" fill="${fill}" stroke-linecap="round" stroke-linejoin="round" ${more}/>`;
const l=(x,y,u,v,c=line,w=1.5,d='')=>path(`M${x} ${y}L${u} ${v}`,c,w,'none',d?`stroke-dasharray="${d}"`:'');
const t=(x,y,text,s=24,c=ink,b=500,align='start',font=ui,more='')=>
  `<text x="${x}" y="${y}" font-size="${s}" fill="${c}" font-weight="${b}" text-anchor="${align}" font-family="${font}" ${more}>${esc(text)}</text>`;
const center=(x,y,txt,s=24,c=ink,w=600,f=ui)=>t(x,y,txt,s,c,w,'middle',f);
const cap=(x,y,txt,s=16,c=green)=>t(x,y,txt,s,c,700,'start',latin,'letter-spacing="2.5"');
const brush=(x,y,txt,s=26,c=blue)=>t(x,y,txt,s,c,600,'start',hand);
const m=(x,y,txt,s=32,c=ink,h=false)=>t(x,y,txt,s,c,h?700:500,'start',h?pen:math,'font-style="italic"');
const g=(x,y,v,scale=1,deg=0,more='')=>`<g transform="translate(${x} ${y}) rotate(${deg}) scale(${scale})" ${more}>${v}</g>`;
const shade=(v,id='shade')=>`<g filter="url(#${id})">${v}</g>`;
const rep=(n,cb)=>Array.from({length:n},(_,i)=>cb(i)).join('');
const border=(x,y,w,h,color=green,dashed=true)=>r(x,y,w,h,color+'0d',5,color,2.4,dashed?'stroke-dasharray="8 6"':'');
const label=(x,y,title,w,fg=green,bg='#dbf4e9',s=19,h=38)=>
  r(x,y,w,h,bg,h/2)+center(x+w/2,y+h/2+s*.35,title,s,fg,650);
const dot=(x,y,n,bg=green,fg=white,size=18)=>circle(x,y,size,bg)+center(x,y+size*.37,n,size*1.15,fg,700,latin);
const iconPaths={
  mark:'M5 14V5H15 M9 19H19V12 M7 17L8 13 18 3 21 6 11 16Z M16 5L19 8',
  book:'M2 5Q6 3 12 6Q18 3 22 5V20Q17 18 12 21Q7 18 2 20Z M12 6V21',
  pen:'M4 20L6 14 16 4Q18 2 20 4T20 8L10 18Z M14 6L18 10 M6 14L10 18',
  high:'M4 17L14 3 21 8 9 20 4 17 M3 21H12 M7 13L13 17',
  eraser:'M3 14L13 3Q14 2 16 4L21 9Q22 10 20 12L12 21H9L3 16Q2 15 3 14Z M7 10L16 18 M11 21H22',
  text:'M3 7V4H21V7 M12 5V20 M8 20H16',
  search:'M16.5 16.5L22 22 M18 10.5A7.5 7.5 0 1 1 3 10.5A7.5 7.5 0 1 1 18 10.5',
  clip:'M6 2V18H22 M2 6H18V22 M10 14L22 2',
  link:'M10 14L14 10 M9 9L14 4A4.25 4.25 0 0 1 20 10L16 14 M15 15L10 20A4.25 4.25 0 0 1 4 14L8 10',
  split:'M2 4H22V20H2Z M12 4V20 M6 7H9V17H6Z',
  vertical:'M2 4H22V20H2Z M2 12H22 M5 7H19V9H5Z',
  page:'M5 2H14L20 8V22H5Z M14 2V8H20 M8 12H16 M8 16H14',
  grid:'M3 3H10V10H3Z M14 3H21V10H14Z M3 14H10V21H3Z M14 14H21V21H14Z',
  back:'M20 12H3L10 5 M3 12L10 19',
  bookmark:'M6 3H18V21L12 16 6 21Z',
  more:'M5 12H5.2M12 12H12.2M19 12H19.2',
  menu:'M4 6H20M4 12H20M4 18H20',
  trash:'M3 6H21M9 6V3H15V6M5 6L7 21H17L19 6M10 10V17M14 10V17',
  folder:'M2 5H10L12 8H22V20H2Z',
  star:'M12 2L15 9 22 10 17 15 18 22 12 18 6 22 7 15 2 10 9 9Z',
  check:'M4 12L10 18 21 5', cross:'M5 5L19 19M19 5L5 19',
  save:'M12 2V16L6 10 M12 16L18 10 M3 15V21H21V15',
  restore:'M3 4V11H10 M3 11A9 9 0 1 1 5 18 M12 7V13L16 15',
  zoom:'M3 3H10M3 3V10M14 3H21V10M3 14V21H10M21 14V21H14M8 12H16M12 8V16',
  undo:'M9 5L3 11 9 17M3 11H14Q21 11 21 19',
  tape:'M2 7L5 9 2 12 5 15 2 17H22L19 15 22 12 19 9 22 7Z',
  moon:'M18 17A9 9 0 0 1 8 3A10 10 0 1 0 21 16Z',
  lock:'M5 10H19V21H5Z M8 10V7A4 4 0 0 1 16 7V10 M12 14V17',
  plus:'M4 12H20M12 4V20', arrow:'M3 12H21 M14 5L21 12 14 19',
  palette:'M20 12Q23 10 20 6Q15 0 8 3T2 14Q4 21 11 21Q16 21 14 17Q12 12 20 12Z M6 10H6.3M10 6H10.3M16 7H16.3M7 15H7.3',
  cut:'M6 8L21 21 M6 16L21 3M8 6A3 3 0 1 1 2 6A3 3 0 1 1 8 6 M8 18A3 3 0 1 1 2 18A3 3 0 1 1 8 18'
};
function ic(name,x,y,size=24,c=ink,w=2){
  if(!iconPaths[name])throw Error(name);
  return g(x-size/2,y-size/2,path(iconPaths[name],c,name==='more'?3.8:w),size/24);
}
function arrow(x,y,X,Y,c=green,w=3){
  return l(x,y,X,Y,c,w)+g(X,Y,path('M-12 -8L0 0 -12 8',c,w),1,Math.atan2(Y-y,X-x)*180/Math.PI);
}
function tick(x,y,ok=true,sz=16){
  return circle(x,y,sz,ok?green:red)+ic(ok?'check':'cross',x,y,sz*1.32,white,3);
}
const defs=`<defs>
 <pattern id="grid" patternUnits="userSpaceOnUse" width="24" height="24"><path d="M24 0H0V24" fill="none" stroke="#c3d5dd" stroke-width="1.25"/></pattern>
 <pattern id="dots" patternUnits="userSpaceOnUse" width="18" height="18"><circle cx="2" cy="2" r="1.15" fill="#a5babf"/></pattern>
 <pattern id="rules" patternUnits="userSpaceOnUse" width="22" height="40"><path d="M0 39.5H22" stroke="#d2e0e2" stroke-width="1.2"/></pattern>
 <pattern id="hatch" patternUnits="userSpaceOnUse" width="12" height="12" patternTransform="rotate(45)"><rect width="12" height="12" fill="#fff1e9"/><path d="M0 0V12" stroke="#e7a893" stroke-width="3"/></pattern>
 <linearGradient id="light" x1="0" x2=".95" y1="0" y2=".8"><stop stop-color="#f9fbfa"/><stop offset=".7" stop-color="#edf4f1"/><stop offset="1" stop-color="#e3f0ef"/></linearGradient>
 <linearGradient id="metal" x1="0" x2="1" y1="0" y2="1"><stop stop-color="#5d7b80"/><stop offset=".15" stop-color="#dcf0ef"/><stop offset=".42" stop-color="#60747e"/><stop offset=".8" stop-color="#253e4a"/><stop offset="1" stop-color="#abc3c4"/></linearGradient>
 <linearGradient id="pen" x1="0" x2="0" y1="0" y2="1"><stop stop-color="#52727c"/><stop offset=".13" stop-color="#9cbac0"/><stop offset=".27" stop-color="#5a7987"/><stop offset=".55" stop-color="#324655"/><stop offset=".88" stop-color="#142632"/><stop offset="1" stop-color="#435661"/></linearGradient>
 <radialGradient id="night" cx=".7" cy=".43" r=".8"><stop stop-color="#257971"/><stop offset=".56" stop-color="#103942"/><stop offset="1" stop-color="#071f2b"/></radialGradient>
 <filter id="shade" x="-45%" y="-55%" width="190%" height="225%"><feDropShadow dx="0" dy="8" stdDeviation="11" flood-color="#133538" flood-opacity=".13"/></filter>
 <filter id="lift" x="-45%" y="-55%" width="190%" height="225%"><feDropShadow dx="0" dy="15" stdDeviation="18" flood-color="#061a22" flood-opacity=".28"/></filter>
</defs>`;
// Bounds and fractions are separate editable runs so they stay aligned across platforms.
function integral(x,y,lo='0',hi='1',c=ink,h=false){
  return t(x,y+11,'∫',53,c,500,'start',math)+t(x+23,y-24,hi,20,c,600,'start',math)+t(x+18,y+12,lo,20,c,600,'start',math);
}
function question(x,y,z=1,c=ink){
  return g(x,y,integral(0,0,'0','1',c)+m(42,0,'2x (1 + x',32,c)+m(160,-15,'2',20,c)+m(172,0,')',32,c)+m(186,-15,'2',20,c)+m(211,0,'dx',32,c),z);
}
const frac=(x,y,top,bottom,c=blue)=>center(x,y-14,top,25,c,600,math)+l(x-15,y-5,x+15,y-5,c,2.2)+center(x,y+20,bottom,25,c,600,math);
function result(x,y,correct=true,z=1){
  const c=correct?blue:'#635458';
  return g(x,y,integral(0,0,correct?'1':'0',correct?'2':'1',c,true)+m(43,0,'u',34,c,true)+m(63,-16,'2',21,c,true)+m(83,0,'du =',32,c,true)+frac(178,-2,correct?'7':'1','3',c)
    +(correct?path('M156 26Q179 23 205 25M163 31L201 30',green,2.8):path('M155 -33L202 22 M199 -31L157 23',red,4)),z,-2);
}
function change(x,y,z=1,c=blue){
  return g(x,y,m(0,0,'u = 1 + x',31,c,true)+m(114,-15,'2',20,c,true)+m(154,0,'du = 2x dx',30,c,true),z,-2);
}
function bounds(x,y,z=1,c=blue){
  return g(x,y,m(0,0,'x :   0',28,c,true)+arrow(91,-8,146,-8,c,2.5)+m(162,0,'1',28,c,true)+
   m(0,46,'u :   1',28,c,true)+arrow(91,38,146,38,c,2.5)+m(162,46,'2',28,c,true)+
   path('M68 5l1 15m-5 -6 5 6 5 -7 M170 6l0 13m-5 -6 5 6 5 -6',red,2.4),z,-1);
}
function cord(x,y,w,c=blue){
  return path(`M${x} ${y} q${w*.6} -9 ${w} -2 l${-w*.78} 8`,c,2.7);
}
function stylus(x,y,z=1,angle=-30){
  return g(x,y,shade(path('M0 0L13 -4 82 -18H535Q552 -18 552 0T535 18H82L13 4Z','#20323f',1,'url(#pen)')+
  path('M0 0L23 -6 23 6Z','#afc5c4',1,'#eef6f6')+l(83,-17,83,17,'#142c38',2)+l(87,-17,87,17,'#99b4b6',1.6)+
  r(151,-8,64,12,'#152e39',6,'#74909a',1)+r(155,-6,56,5,'#344e59',4)+l(497,-17,497,17,'#a8f0df',3)+
  cap(388,3,'INKSLATE',10,'#e0efee'),'lift'),z,angle);
}
function toolbar(x,y,w,active='pen',h=56){
  const tools=['pen','high','tape','eraser','cut','text','clip','undo'];
  return g(x,y,r(0,0,w,h,'#faf9ff',12)+tools.map((name,i)=>{
    let cx=30+i*(w-176)/8;
    return (active===name?circle(cx,h/2,20,lilac):'')+ic(name,cx,h/2,24,active===name?purple:ink);
  }).join('')+['#1b3450','#2a5eb5','#cb493e','#ffba36'].map((c,i)=>circle(w-137+i*35,h/2,11,c)).join('')+circle(w-102,h/2,15,'none',purple,2));
}
function sheet(x,y,w,h,texture='grid',rad=8){
  return shade(r(x,y,w,h,paper,rad,line))+r(x,y,w,h,`url(#${texture})`,rad);
}
function textbook(x,y,width=420,dark=false,focus=false){
  const c=dark?'#f2f5f2':ink, dim=dark?'#c1d6d9':muted, gr=dark?'#82ebcb':green;
  return g(x,y,r(0,0,420,346,dark?'#21313e':paper,4,dark?'#324855':line)+
    cap(29,39,'CALCULUS   /   03',15,gr)+t(390,39,'12',17,dim,600,'end',latin)+l(28,57,391,57,dark?'#54626e':line)+
    t(29,102,'换元积分法',31,c,700)+t(29,143,'例 04    计算下列定积分。',21,c,550)+
    (focus?border(57,164,303,91,gr):'')+question(79,221,1.06,c)+
    t(29,294,'提示   先确定新变量的取值范围。',20,dim)+l(29,315,390,315,dark?'#54626e':line),width/420);
}
function sourceCard(x,y,width=330){
  return g(x,y,r(0,0,330,144,paper,8,'#5c9eb0',2)+question(42,67,1)+r(1,99,328,44,'#e4f1f8',7)+
    t(19,128,'P.12 · 积分练习',19,'#275274',600)+ic('link',300,121,23,blue),width/330);
}
function stage(x,y,n,title,w=22){
  return dot(x+16,y-8,n,green,white,16)+t(x+45,y,title,w,ink,700);
}
function frame(num,title,desc,foot,body){
  const top=r(0,0,1536,864,'url(#light)')+
    ic('mark',77,54,35,green,2.3)+t(103,64,'InkSlate',29,ink,700,'start',latin)+
    l(234,42,234,66,'#92aba9',1.4)+cap(256,60,'1.2.0    /    FIELD GUIDE',16)+
    t(1385,62,'操作示意',19,muted,600,'end')+l(1406,44,1406,65,'#9db6b7')+t(1473,65,num,32,green,700,'end',latin)+
    t(60,144,title,51,ink,750)+t(63,191,desc,25,muted,500)+
    l(64,791,1472,791,'#b7cdca')+circle(72,827,7,green)+t(94,835,foot,22,ink,550)+
    rep(10,i=>r(1228+i*25,823,18,5,i+1===+num?green:'#b5ccca',3));
  return top+body;
}
const art={};
