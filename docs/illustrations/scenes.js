// Each function returns the editable layers of one scene.
art['01-cover']=()=>{
  const bezel=shade(r(0,0,951,660,'url(#metal)',49)+r(3,3,945,652,'#0a161f',47,'#526973',1.2),'lift')+
    r(110,-3,52,4,'#99aeb0',2)+r(176,-3,52,4,'#99aeb0',2)+circle(12,326,5,'#2c454e')+circle(12,326,2,'#112531');
  const window=r(23,22,905,610,'#dbe6e8',26)+r(23,22,905,87,white,24)+r(23,79,905,51,'#f5f3fd')+
    ic('back',53,52,24)+label(81,34,'积分练习',128,purple,lilac,19,36)+
    label(216,34,'错题笔记',126,ink,'#f0edf8',19,36)+
    ['split','grid','link','search','clip','text','zoom'].map((n,i)=>ic(n,392+i*48,52,23,i===0?purple:ink)).join('')+
    dot(498,39,'1',red,white,9)+t(724,59,'12 / 24',19,ink,600)+ic('bookmark',837,52,24)+ic('more',891,52,27)+
    toolbar(32,79,688,'pen',50)+t(767,111,'仅笔',18,purple,650)+ic('undo',877,103,24);
  const lesson=r(27,134,439,486,white,10)+r(27,134,439,486,'url(#grid)',10)+
    textbook(46,150,401,false,true)+
    g(66,518,brush(0,0,'换元时，别忘了上下限！',27,red)+cord(139,13,141,red),1,-4)+
    path('M337 467Q386 420 352 383L352 402M352 383L368 390',red,3)+
    r(470,326,5,62,'#778795',3);
  const notebook=r(479,134,445,486,paper,10)+r(479,134,445,486,'url(#dots)',10)+
    t(508,184,'错题笔记',30,ink,700)+t(883,183,'03 / 定积分',18,muted,500,'end')+
    sourceCard(510,204,371)+change(526,410,1.07)+
    result(524,480,false,.95)+brush(750,474,'错：沿用原限',22,red)+
    path('M519 558L882 547','#f9df78',35)+result(527,564,true,1.02)+brush(753,561,'订正',26,green)+tick(840,551,true,14);
  return r(0,0,1536,864,'url(#night)')+
    g(0,0,r(0,0,1536,864,'url(#dots)'),1,0,'opacity=".10"')+
    rep(5,i=>circle(1238,443,396+i*43,'none','#9ff8d717',1.25))+
    r(75,82,73,73,mint,20)+ic('mark',111,119,53,'#103d40',1.9)+
    cap(171,114,'INKSLATE',20,mint)+cap(172,144,'ANDROID   /   1.2.0',14,'#c6dede')+
    t(68,293,'InkSlate',104,white,700,'start',latin,'letter-spacing="-4"')+
    t(71,388,'把错因写在',57,white,700)+t(71,467,'原题旁边。',60,mint,700)+
    path('M77 491 Q164 478 321 488L165 493','#77edce',3)+
    t(77,562,'PDF 批注与手写笔记',32,white,650)+
    t(78,617,'留白演算，摘录原题。',25,'#c2dddf')+
    t(78,657,'复习时，按备注找回这一步。',25,'#c2dddf')+
    l(77,760,441,760,'#82b0ac',1)+
    t(77,801,'Android 13+',21,mint,650)+t(237,801,'离线使用',21,white,600)+
    g(485,118,bezel+window+lesson+notebook,1,-3.2)+
    stylus(965,806,.98,-14)+t(1467,824,'01    /    学习场景示意',17,'#badad6',600,'end');
};
art['02-writing']=()=>{
  const tools=toolbar(107,248,875,'high',62)+r(997,248,426,62,'#f6f4fb',12)+
    l(1031,279,1061,279,ink,2)+l(1096,279,1126,279,ink,4)+l(1161,279,1191,279,ink,8)+
    ic('palette',1252,279,28,purple)+t(1276,287,'调色',20,purple,650)+ic('star',1378,279,26);
  const penMarks=path('M131 416 Q149 378 164 409T198 403Q217 384 229 408T262 408',blue,2.5)+
    path('M138 461Q184 491 234 454Q312 391 369 406Q422 421 316 480Q373 438 365 420Q350 401 285 450Q182 515 138 461Z','none',0,blue)+
    brush(337,493,'轻 → 重',22);
  const marker=path('M594 433L913 432','#ffd55f',35)+brush(602,443,'先改积分限，再求原函数。',25,ink)+
    l(584,407,922,407,'#a6babf',1.5,'6 6')+t(600,488,'调色 → 荧光笔自动拉直',20,muted,550);
  const rub=m(1057,447,'u = x + 1',28,ink,true)+path('M1048 449L1115 413L1068 462L1161 405L1111 466L1185 418',red,4)+
    arrow(1210,437,1253,437,muted,2.3)+r(1280,405,112,64,'none',8,'#80a7ab',2,'stroke-dasharray="5 6"')+
    ic('check',1335,437,31,green)+t(1050,498,'开启后，快速来回划两趟',20,muted);
  const shapes=path('M144 654L205 575L255 659L142 651',muted,3)+arrow(273,624,321,624,muted,2)+
    path('M344 655L395 575L446 655Z',blue,3)+[[344,655],[395,575],[446,655]].map(([x,y])=>circle(x,y,5,white,blue,2.5)).join('');
  const tape=brush(594,622,'积分上限',25)+m(756,627,'u = 2',29,ink,true)+
    r(743,592,157,47,'#49c3a7',4)+brush(594,688,'轻点揭开',25)+
    m(765,690,'u = 2',29,ink,true)+r(743,656,157,47,'#49c3a74f',4);
  const cut=path('M1055 622Q1152 581 1192 620M1260 636Q1326 654 1392 598',blue,7)+
    circle(1227,629,30,'#fffefbdb','#798da0',2)+ic('eraser',1227,628,28,muted)+
    t(1051,702,'再点已选橡皮，调半径或仅擦荧光笔',19,muted);
  return frame('02','从落笔到订正，六种常用操作','先在笔盒选工具。蓝色是笔迹，黄色是高亮，绿色胶带可反复揭开。',
    '长按快捷色可以换色。需要涂抹即擦时，在「设置」中开启，用钢笔、圆珠笔或虚线笔操作。',
    sheet(73,222,1389,538,'rules',20)+tools+l(106,322,1429,322)+l(531,342,531,723)+l(993,342,993,723)+
    l(108,519,1428,519)+
    ['压感钢笔与防抖','荧光笔拉直','涂抹即擦','一笔成形','遮挡答案','切分擦除'].map((s,i)=>stage(124+462*(i%3),374+190*Math.floor(i/3),i+1,s,25)).join('')+
    penMarks+marker+rub+shapes+t(137,711,'画完停顿约 400 毫秒再抬笔',20,muted)+tape+cut);
};
art['03-pdf']=()=>{
  const chart=(x,y,dark)=>g(x,y,l(0,99,378,99,dark?'#91aeba':'#9bb4bd',2)+
    l(0,100,0,0,dark?'#91aeba':'#9bb4bd',2)+
    path('M4 93Q176 86 350 3L350 98H4Z','none',0,dark?'#5bc9a640':'#54c9ae40')+
    path('M4 93Q176 86 350 3',dark?'#77e9c8':green,4)+m(24,27,'u = 1 + x',21,dark?mint:ink)+m(100,17,'2',14,dark?mint:ink)+
    t(353,123,'x',20,dark?mint:ink,500,'start',math));
  const day=shade(r(66,232,425,513,paper,13,line))+textbook(69,235,419)+chart(95,581,false)+
    label(87,212,'日间',98,white,green,20,40);
  const night=shade(r(519,232,425,513,'#21313e',13))+textbook(522,235,419,true)+chart(550,581,true)+
    label(542,212,'智能反色',148,ink,mint,20,40);
  const lens=path('M776 414L1030 289M776 468L1030 510',green,2,'none','stroke-dasharray="6 8"')+
    circle(762,439,33,'none','#5adabf',3)+shade(circle(1150,398,161,white))+
    circle(1150,398,151,'#21313e',green,4)+g(1023,421,m(0,0,'(1 + x',54,white)+m(141,-27,'2',32,mint)+m(164,0,')',54,white)+m(189,-27,'2',32,mint),1.05)+
    path('M1256 517L1338 601','#154952',22)+path('M1259 510L1341 594','#3d7d7a',8)+
    label(1282,252,'局部放大',147,green,'#d0ebe3',21)+center(1150,502,'分块渲染',19,mint);
  return frame('03','读清小字，切换日夜显示','双指张合缩放，轻点缩放百分比复位。护眼模式可以选「智能反色」或「柔和暗膜」。',
    '清晰度只影响屏幕显示。内存紧张时应用会降低清晰度，护眼效果不会写入导出的 PDF。',
    day+night+lens+t(985,626,'设置  /  PDF 渲染清晰度',24,ink,700)+
    ['标准 1.0×','高清 1.5×','超清 2.0×'].map((a,i)=>label(986+i*163,651,a,151,i===1?white:ink,i===1?green:white,22,52)).join('')+
    center(1061,741,'节省内存',19,muted)+center(1224,741,'默认',19,green)+center(1387,741,'精细图纸',19,muted));
};

// Side-by-side and stacked panes use independent page transforms.
art['04-split']=()=>{
  function layout(x,vertical){
    const pane=r(0,0,662,428,'#dde5e8',21,'#17343e',8)+
      r(7,7,648,52,white,14)+label(21,16,'积分练习',119,purple,lilac,17,34)+
      label(146,16,'错题笔记',121,ink,'#f0eff6',17,34)+ic(vertical?'vertical':'split',317,33,26,purple)+
      t(344,40,'双开',18,purple,600)+ic('search',429,33,24)+ic('clip',485,33,24)+ic('more',616,33,26);
    const horizontal=r(13,66,308,346,paper,9)+textbook(18,102,298,false,true)+
      r(340,66,308,346,paper,9)+r(340,66,308,346,'url(#dots)',9)+
      sourceCard(359,90,268)+change(365,258,.84)+result(401,334,true,.94)+
      r(327,196,7,76,'#657783',4);
    const stacked=r(13,67,635,167,paper,8)+t(37,120,'例 04',24,ink,700)+t(37,163,'换元积分法',23,muted)+
      border(242,89,348,116)+question(275,160,1.13)+r(13,253,635,160,paper,9)+r(13,253,635,160,'url(#grid)',9)+
      sourceCard(32,274,247)+change(319,304,.96)+result(370,373,true,.93)+r(292,240,76,7,'#657783',4);
    const grip=circle(0,0,28,green,white,4)+path('M-17 0H17 M-10 -7L-17 0 -10 7 M10 -7L17 0 10 7',white,2.7);
    return g(x,283,shade(pane)+(vertical?stacked:horizontal)+(vertical?g(331,243,grip,1,90):g(330,223,grip)));
  }
  return frame('04','同一道题，换个方向对照','点「双开」选择另一本文档。打开「更多」，选择「切换上下分屏」或「切换左右分屏」。',
    '拖动中间的分隔线可调整比例（25%–75%）。两个窗格分别翻页和缩放，轻点笔记中的摘录卡可回到原文。',
    stage(82,251,'A','左右分屏   /   左看原题，右写笔记',24)+
    stage(800,251,'B','上下分屏   /   上读题干，下看订正',24)+layout(80,false)+layout(796,true)+
    center(411,760,'左右拖动分隔线',22,green)+center(1127,760,'上下拖动分隔线',22,green));
};
art['05-storage']=()=>{
  const cylinder=(x,y)=>g(x,y,shade(path('M0 35V146A118 33 0 0 0 236 146V35Z',green,2,'#c2ecdc')+
    path('M0 76A118 33 0 0 0 236 76M0 114A118 33 0 0 0 236 114',green,2.4)+
    ' <ellipse cx="118" cy="35" rx="118" ry="33" fill="#f1fffa" stroke="#007966" stroke-width="2.4"/>')+
    center(118,45,'Room',30,green,700,latin)+label(53,85,'数据库 v6',130,white,green,21,42));
  const pages=rep(3,i=>g(144+i*19,341+i*12,shade(r(0,0,150,174,i===2?paper:'#f9fcfa',9,'#63828a',2))+
    (i===2?r(13,17,125,140,'url(#rules)')+path('M18 130Q60 66 73 119Q94 148 122 57',blue,4)+ic('pen',92,54,55,green,1.7):''),1,(i-1)*9));
  const zipped=g(1118,323,shade(path('M0 19Q0 0 20 0H96L128 33H250Q268 33 268 50V190H0Z','#826624',2,'#fac653')+
    r(0,65,268,136,'#ffdc80',12,'#ad8730',2))+
    r(120,67,28,134,'#765b23')+rep(8,i=>r(i%2===0?121:133,69+i*9,14,6,'#ffebae'))+
    r(114,140,40,18,'#374753',3)+r(122,151,24,33,'#f6f7f2',5,'#374753',4)+cap(19,123,'ZIP',26,'#513e13'));
  return frame('05','从本地书库到一份 ZIP 备份','笔记和导入的 PDF 副本保存在应用私有目录。通过「设置」导出整库 ZIP，在应用目录外另存一份副本。',
    '整库恢复会替换书库和回收站。请先另存现有书库。系统文件选择器中的云盘由相应服务处理。',
    r(62,233,817,511,'#e1f1ed',25,'#9ccfc1',2)+ic('lock',106,276,29,green)+t(134,284,'应用私有目录',24,green,700)+
    t(840,281,'无需登录   /   不提供云同步',19,muted,500,'end')+l(93,307,847,307,'#c0dcd4')+
    pages+cylinder(544,336)+l(389,429,515,429,'#528b82',2.4,'5 6')+circle(390,429,5,green)+circle(515,429,5,green)+
    center(251,579,'页面与资源',29,ink,700)+center(251,622,'按页保存笔迹与图形',22,muted)+center(251,657,'另存 PDF 副本和图片',22,muted)+
    center(660,579,'书库与索引',29,ink,700)+center(660,622,'记录页序、留白和书签',22,muted)+center(660,657,'关联摘录卡片与备注',22,muted)+
    t(1190,282,'选择保存位置',25,ink,700)+
    arrow(900,429,1081,429,green,4)+center(987,402,'整库备份',23,green)+
    center(987,467,'手动导出',19,muted)+zipped+
    center(1252,579,'书库副本',29,ink,700)+center(1252,622,'保留可编辑的页面',22,muted)+center(1252,657,'也包含回收站内容',22,muted)+
    label(1078,691,'在应用目录外确认 ZIP 已保存',350,'#654512','#fff0be',20,43));
};
art['06-margins']=()=>{
  const controls=shade(r(62,231,416,523,'#f9f7ff',25,'#ded9e8'))+
    t(88,282,'页面留白',27,ink,700)+t(449,280,'重置留白',18,purple,650,'end')+
    ['右','下','左','上'].map((s,i)=>r(87+94*i,306,84,75,i?'#ece9f2':purple,13)+
      center(129+i*94,334,s,19,i?ink:white)+center(129+i*94,363,i?'0%':'50%',20,i?ink:white)).join('')+
    ['0%','+30%','+50%','+100%'].map((s,i)=>r(87+94*i,398,84,39,i===2?lilac:white,10,'#b8b2c6')+center(129+i*94,425,s,17,i===2?purple:ink)).join('')+
    l(94,471,446,471,'#cfc9df',6)+l(94,471,211,471,purple,6)+circle(211,471,10,purple)+
    t(88,518,'留白底纹',21,ink,650)+
    ['空白','横线','点阵','方格'].map((s,i)=>r(87+94*i,538,84,42,i===3?lilac:white,10,'#b8b2c6')+center(129+i*94,566,s,19,i===3?purple:ink)).join('')+
    label(87,608,'仅当前页',138,purple,lilac,19,46)+label(234,608,'应用到全本所有页',215,ink,'#ece9f2',19,46)+
    t(279,715,'取消',20,purple,650,'end')+label(305,680,'应用留白',143,white,purple,20,52);
  const original=(x,y)=>g(x,y,textbook(0,0,320,false,true)+
    t(24,301,'解   令新变量为',19,muted)+m(173,301,'u = 1 + x',20,ink)+m(246,291,'2',13,ink)+
    l(24,325,294,325)+l(24,358,294,358)+l(24,391,294,391));
  const after=sheet(980,289,480,420,'grid',4)+r(980,289,320,420,paper)+original(980,289)+
    l(1300,288,1300,711,green,2.5,'6 5')+
    brush(1317,351,'检查积分限',23,blue)+bounds(1312,414,.7)+
    g(1317,516,brush(0,0,'原限有误',22,red)+result(0,52,false,.6)+brush(0,102,'改成 1 到 2',21,green)+result(0,148,true,.6))+
    l(1300,727,1460,727,green,2)+l(1300,720,1300,735,green,2)+l(1460,720,1460,735,green,2)+center(1380,760,'+50%',22,green);
  return frame('06','给原题留出一栏草稿纸','在「更多 → 页面留白」选右侧 +50%，底纹选「方格」。点「应用留白」，原 PDF 内容保持原来的尺寸。',
    '更改留白会清空对应页面的撤销记录。缩小时若会裁掉内容，应用会拦下修改，全本操作也会整批保留原状。',
    controls+stage(540,256,1,'原页',24)+stage(981,256,2,'原页 + 右侧留白',24)+
    shade(r(540,289,320,420,paper,4,line))+original(540,289)+arrow(887,495,947,495,green,4)+after);
};

art['07-export']=()=>{
  const mock=(x,cropped)=>{
    const y=319;
    const main=shade(r(x,y,cropped?348:522,384,paper,3,line))+
      textbook(x,y,348,false,false)+
      path(`M${x+62} ${y+211}q75 -6 213 0`,'#ffd557',6)+
      change(x+30,y+342,.89);
    const margin=cropped?r(x+348,y,174,384,'url(#hatch)')+
      r(x+362,y+129,146,125,'#fffaf5',12,'#f2c6b2')+ic('cut',x+435,y+171,36,red)+
      center(x+435,y+224,'排除演算',23,red,700)+l(x+348,y-5,x+348,y+389,red,3,'9 6'):
      r(x+348,y,174,384,'url(#grid)')+
      l(x+348,y,x+348,y+384,green,2,'8 6')+brush(x+367,y+54,'检查积分限',24)+
      bounds(x+369,y+114,.75)+brush(x+366,y+205,'沿用原限 ×',22,red)+
      result(x+371,y+248,false,.66)+brush(x+368,y+302,'换限后',23,green)+result(x+368,y+350,true,.67);
    return main+margin;
  };
  function select(x,on){
    return r(x,237,553,58,'#f9f7ff',16,'#d2ccdf')+
      r(x+19,252,28,28,on?purple:white,5,purple,2.4)+(on?ic('check',x+33,266,24,white,3):'')+
      t(x+67,274,'仅导出原 PDF 区域（忽略留白）',24,ink,600);
  }
  return frame('07','同一页批注，导出两种范围','进入「更多 → 导出」，先选页码，再决定是否保留页边。两份文件都包含原 PDF 区域内的批注。',
    '这个选项只针对批注 PDF 中的原 PDF 页。它不会删除书库中的留白，也不会裁掉新插入的笔记页。',
    select(147,false)+select(836,true)+mock(162,false)+mock(851,true)+
    l(769,245,769,731,'#9ebdb8',2,'7 9')+
    tick(190,745)+t(222,753,'默认保留右侧方格与演算',24,green,700)+
    ic('cut',881,743,34,red)+t(915,753,'勾选后仅保留白纸区域',24,red,700)+
    label(1217,720,'斜线区不会导出',201,red,'#ffe8dd',20,43));
};
art['08-excerpt']=()=>{
  const left=shade(r(77,252,460,371,paper,8,line))+textbook(81,252,452,false,true)+
    [[142,429],[468,429],[142,526],[468,526]].map(([x,y])=>r(x-6,y-6,12,12,green,2)).join('');
  const right=sheet(996,252,460,371,'dots',10)+t(1027,302,'错题笔记',27,ink,700)+
    sourceCard(1030,325,392)+result(1100,558,true,1)+tick(1350,547)+
    brush(1055,604,'原题和订正放在一起',23);
  const paths=path('M493 446 C618 282 878 266 1010 383',green,4)+path('M988 384L1010 383 1007 361',green,4)+
    path('M1009 472 C882 644 642 640 493 501',blue,4)+path('M497 523L493 501 516 501',blue,4);
  return frame('08','摘下题目，也留下回去的路','在 PDF 里点「摘录」并拖出选框。选择已有笔记或「新建摘录笔记」，生成带来源页码的卡片。',
    '两种删除方式都会移除摘录备注，操作无法撤销。想暂时隐藏原文上的框，可以关掉「显示原文摘录框」。',
    stage(78,233,1,'PDF 原文',23)+stage(996,233,2,'笔记里的摘录卡片',23)+left+right+paths+
    center(767,272,'框选后发送到笔记',24,green)+
    label(583,372,'原文框 → 跳转至引用处',371,green,'#d6f2e8',23,52)+
    ic('link',767,458,38,muted)+
    center(768,531,'轻点卡片，回到原题',24,blue)+
    r(73,651,1386,114,'#fffdf9',17,'#d7ddd6')+ic('trash',121,705,35,red)+t(155,715,'删除摘录',26,red,700)+
    l(321,675,321,742)+t(358,699,'仅解除链接',24,ink,700)+t(358,738,'保留笔记里的摘录图片',22,muted)+
    l(835,675,835,742)+t(872,699,'连同删除笔记里的摘录卡片',24,ink,700)+t(872,738,'移除链接，也移除这张卡片',22,muted));
};
art['09-search']=()=>{
  const panel=shade(r(65,298,428,448,'#fbf8ff',20,'#dad6eb'))+
    t(94,346,'摘录栏 · 1',24,ink,700)+ic('cross',453,338,26)+
    label(92,370,'本页摘录',131,ink,lilac,20,44)+r(233,370,129,44,'none',14,'#c6bfd3',2)+
    center(298,399,'全书摘录',20,muted)+t(96,458,'第 12 页 · 错题笔记',21,purple,650)+
    r(98,479,362,98,white,10)+question(148,544,1.05)+t(96,622,'换元忘改积分限',26,ink,650)+
    t(91,700,'删除',19,red,550)+t(166,700,'跳转至引用处',19,purple,550)+
    label(326,667,'编辑备注',136,purple,lilac,20,49);
  const editor=shade(r(551,298,421,191,'#f7f4fd',21,'#d8d3e2'))+t(576,340,'摘录备注',22,ink,700)+
    r(576,360,371,69,white,10,purple,2)+t(598,405,'换元忘改积分限',25,ink,550)+l(780,375,780,415,purple,2)+
    t(582,466,'7 / 500',19,muted)+t(936,466,'完成',21,purple,650,'end');
  const search=shade(r(551,527,421,220,white,19,line))+
    r(571,546,380,59,'#f0eef7',27)+ic('search',605,576,26,purple)+t(635,584,'积分限',24,ink,650)+ic('cross',916,575,24,muted)+
    t(582,654,'摘录备注 · 第 12 页',22,ink,700)+r(678,677,83,35,'#ffe686',4)+
    t(582,704,'换元忘改积分限',24,ink,500)+ic('arrow',916,695,29,green);
  const target=shade(r(1034,298,434,449,paper,11,line))+textbook(1041,306,420,false,true)+
    path('M1112 553Q1220 547 1376 552',gold,5)+label(1090,664,'定位到第 12 页的原文框',318,green,'#d6f2e8',21,52);
  return frame('09','记下错因，用三个字找到原题','在「摘录栏」点「编辑备注」，写下“换元忘改积分限”。下次在书库或原 PDF 的搜索框中输入“积分限”。',
    '每条备注最多 500 字。搜索结果会定位到原文区域，要看解题笔记，再点「跳转至引用处」。',
    stage(68,261,1,'找到摘录',26)+stage(553,261,2,'写备注，再搜索',26)+stage(1036,261,3,'点中搜索结果',26)+
    panel+editor+search+target+arrow(500,396,538,396,green,3)+arrow(983,647,1020,647,green,3));
};
art['10-library']=()=>{
  function thumb(x,title,pdf){
    return g(x,410,r(0,0,151,218,pdf?'#eaf0f2':'#ebeee9',15)+
      (pdf?r(7,8,137,202,paper,5)+textbook(7,12,137,false,true)+l(17,150,133,150)+l(17,170,133,170)+l(17,190,133,190):r(7,8,137,202,paper,5)+r(7,8,137,202,'url(#dots)',5)+
       sourceCard(12,27,127)+change(15,119,.40)+result(25,162,true,.49))+
      t(1,255,title,22,ink,650)+g(139,247,ic('more',0,0,27,ink),1,90)+
      t(1,290,pdf?'PDF · 24 页':'A4 · 6 页',19,muted));
  }
  const uiMain=shade(r(64,238,816,515,white,28,line))+r(83,255,187,480,'#f3f5f7',21)+
    t(105,306,'InkSlate',29,ink,700,'start',latin)+
    ['我的书库','收藏夹','回收站','标签'].map((s,i)=>
      r(94,340+i*68,165,52,i?'none':lilac,22)+ic(['book','star','trash','menu'][i],122,366+i*68,25,i===2?red:ink)+
      t(148,375+i*68,s,21,i===2?red:ink,600)).join('')+
    r(296,268,474,60,'#f4f2fa',26)+ic('search',328,298,28,muted)+t(356,306,'搜索标题、标签、正文',21,muted,500)+
    ic('save',808,288,24,ink)+center(808,321,'导入',16,muted)+
    t(299,378,'我的书库',24,ink,700)+t(579,377,'排序',18,purple,600)+label(678,344,'＋ 新笔记',158,white,purple,20,47)+
    thumb(299,'积分练习',true)+thumb(469,'错题笔记',false)+
    shade(r(641,407,239,247,'#faf8ff',15,'#ded9e6'))+
    ['管理标签','导出单本备份（.zip）','移动到…','重命名','移入回收站'].map((s,i)=>(i===4?r(650,601,218,46,'#ffebe6',9):'')+
      t(660,448+i*46,s,i===1?18:21,i===4?red:ink,550)).join('');
  const trash=shade(r(976,353,487,314,white,24,line))+ic('trash',1021,402,30,red)+t(1054,412,'回收站',27,ink,700)+
    t(1435,409,'清空回收站',18,red,500,'end')+l(1004,439,1436,439)+r(1004,463,429,75,'#f6f8f9',10)+
    ic('book',1044,500,32,green)+t(1080,510,'错题笔记',23,ink,650)+g(1396,501,ic('more',0,0,27),1,90)+
    shade(r(1194,527,225,123,'#fcfaff',15,'#dad3eb'))+ic('restore',1229,563,24,green)+
    t(1258,572,'恢复',22,green,700)+t(1221,626,'彻底删除',21,red,500);
  return frame('10','误删了一本笔记，去哪里找回','在书库按标题、标签或正文查找文档。点文档旁的「⋮」打开管理菜单，选择「移入回收站」。',
    '移入回收站的项目可以恢复。「彻底删除」和「清空回收站」会永久移除对应内容，操作前请核对备份。',
    uiMain+trash+arrow(899,606,957,606,red,3.5)+
    stage(986,284,1,'在书库导航里打开「回收站」',24)+
    stage(987,731,2,'点文档菜单 → 恢复',24));
};
