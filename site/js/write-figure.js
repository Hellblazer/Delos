// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws the way of one write, along the page or down it.
const names=['Eve','Dan','Ben','Ada','Hana','Cleo','Finn','Gus','Ivo','June'];
const par=[ // parents[level 1..4][lane D B A H] -> lanes on the level before
 [[0,1,2],[1,2,3],[0,2,3],[1,2,3]],
 [[0,1,3],[1,2,3],[0,2,3],[1,2,3]],
 [[0,1,2],[0,1,3],[1,2,3],[0,2,3]],
 [[0,1,2],[1,2,3],[0,2,3],[0,1,3]]];
const ordered={'0,1':1,'0,2':1,'0,3':1,'1,3':1};
// first arrivals of the block: from committee lane, to member row, step
const pass=[[0,0,1],[1,5,1],[2,7,1],[3,8,1],[1,6,2,5],[3,9,2,8]];
const el=(t,a,x='')=>`<${t} ${Object.entries(a).map(([k,v])=>`${k}="${v}"`).join(' ')}>${x}</${t}>`;
export function writeFigure(tall){
 const X=tall?{lane:[22,84,130,176,222,268,292,316,340,364]}:{lane:[132,184,228,272,316,362,384,406,428,450]};
 // time coordinates
 const T=tall?{lab:0,start:128,offer:150,ben:190,lv:[330,384,438,492,546],dec:578,blk:690,cert:748,push:850,p1:890,p2:920,ex:1006,res:1040,end:1062}
             :{start:112,offer:138,ben:206,lv:[262,344,426,508,590],dec:632,blk:706,cert:790,push:790,p1:872,p2:912,ex:984,res:1046,end:1080};
 const L=X.lane, C=[L[1],L[2],L[3],L[4]];
 const p=(t,l)=>tall?[l,t]:[t,l];
 let o='';
 const line=(t1,l1,t2,l2,c,extra={})=>{const a=p(t1,l1),b=p(t2,l2);o+=el('line',{x1:a[0],y1:a[1],x2:b[0],y2:b[1],class:c,...extra})};
 const txt=(x,y,s,a={})=>{o+=el('text',{x,y,'font-size':15,...a},s)};
 const dot=(t,l,r,a)=>{const q=p(t,l);o+=el('circle',{cx:q[0],cy:q[1],r,...a})};
 const sq=(t,l,s,a)=>{const q=p(t,l);o+=el('rect',{x:q[0]-s/2,y:q[1]-s/2,width:s,height:s,...a})};
 const para=(x,y,lines,num)=>{lines.forEach((s,i)=>txt(x,y+i*17,s,{'font-size':15}))};
 // life lines
 names.forEach((n,i)=>{const com=i>0&&i<5;
  line(T.start,L[i],T.end,L[i],com?'c':'s',com?{'stroke-opacity':.32,'stroke-width':1.5}:{});
  if(tall) txt(L[i],T.start-8,n,{'font-size':i>4?12:14,'text-anchor':i>4?'start':'middle',...(i>4?{transform:`rotate(-60 ${L[i]} ${T.start-8})`}:{}),style:com?'fill:var(--com)':''});
  else txt(T.start-10,L[i]+5,n,{'text-anchor':'end',style:com?'fill:var(--com);font-weight:500':'','font-size':i>4?14:16});
 });
 // offer
 const app=tall?null:96;
 if(!tall){txt(T.start-10,app+5,'the application',{'text-anchor':'end','font-style':'italic'});
  line(T.start,app,T.offer,app,'w');line(T.offer,app,T.offer,L[0],'w');}
 if(tall)line(T.start,L[0],T.offer,L[0],'w');
 dot(T.offer,L[0],3.6,{style:'fill:var(--key)'});
 line(T.offer,L[0],T.ben,L[2],'w');line(T.ben,L[2],T.lv[0],L[2],'w');
 // the graph
 C.forEach(l=>{line(T.lv[0]-(tall?22:34),l,T.lv[0],l,'s',{'stroke-dasharray':'2 3'})});
 par.forEach((lv,k)=>lv.forEach((ps,u)=>ps.forEach(q=>{const hot=k==0&&u==3&&q==1;line(T.lv[k],C[q],T.lv[k+1],C[u],hot?'w':'k',hot?{}:{style:'stroke-width:.8;stroke-opacity:.5'})})));
 T.lv.forEach((t,k)=>C.forEach((l,u)=>{const f=ordered[k+','+u],w=k==0&&u==1;
  dot(t,l,5,{style:`fill:${w?'var(--write)':f?'var(--ink)':'var(--bg)'};stroke:${w?'var(--write)':'var(--ink)'}`,'stroke-width':1.2});}));
 dot(T.lv[1],C[3],9,{fill:'none',style:'stroke:var(--ink)','stroke-width':1.2});
 // blocks and signatures
 C.forEach((a,i)=>C.forEach((b,j)=>{if(i!=j)line(T.blk,a,T.cert,b,'g',{'stroke-opacity':.75})}));
 C.forEach(l=>{sq(T.blk,l,12,{style:'fill:var(--bg);stroke:var(--ink)','stroke-width':1.4});dot(T.blk,l,2.6,{style:'fill:var(--write)'});});
 // the certified blocks pass on
 pass.forEach(([c,m,s,from])=>{const t2=s==1?T.p1:T.p2;
  if(s==1)line(T.push,C[c],t2,L[m],'k',{'stroke-width':1.2});else line(T.p1,L[from],t2,L[m],'k',{'stroke-width':1.2});});
 const block=(t,l)=>{sq(t,l,12,{style:'fill:var(--ink)'});dot(t,l,2.6,{style:'fill:var(--write)'});};
 C.forEach(l=>block(T.cert,l));if(tall)C.forEach(l=>block(T.push,l));[[0,1],[5,1],[7,1],[8,1],[6,2],[9,2]].forEach(([m,s])=>block(s==1?T.p1:T.p2,L[m]));
 // executed in ten databases: the same rows everywhere
 L.forEach((l,i)=>{const s=i>4?14:18,q=p(T.ex,l);
  o+=el('rect',{x:q[0]-s/2-2,y:q[1]-s/2,width:s+4,height:s,style:'fill:var(--bg);stroke:var(--ink)','stroke-width':1});
  for(let r=1;r<4;r++){const y=q[1]-s/2+r*s/4;o+=el('line',{x1:q[0]-s/2+1,x2:q[0]+s/2-1,y1:y,y2:y,style:`stroke:${r==3?'var(--write)':'var(--line)'};stroke-width:${r==3?2:1}`})}});
 if(!tall){line(T.ex+14,L[0],T.res,L[0],'w');line(T.res,L[0],T.res,app,'w');line(T.res,app,T.end,app,'w');txt(T.end+6,app+5,'result',{'font-style':'italic'});}
 // direct labels
 if(!tall){
  const y0=22;
  txt(112,y0,'Submit',{'font-weight':700});txt(262,y0,'Order',{'font-weight':700});txt(700,y0,'Certify',{'font-weight':700});txt(838,y0,'Distribute',{'font-weight':700});txt(968,y0,'Execute',{'font-weight':700});
  para(112,y0+18,['Eve signs the write','and sends it to Ben.']);
  para(262,y0+18,['Ben includes it in its next unit. Each unit references units of at least','three members on the previous level. There is no leader, and the','order does not depend on clocks.']);
  para(700,y0+18,['All four create the','same block. Three','signatures certify it.']);
  para(838,y0+18,['Members check','the signatures and','forward the block.']);
  para(968,y0+18,['All ten databases','apply the write. Eve','returns the result.']);
  T.lv.forEach((t,k)=>txt(t,L[4]+24,k?`+${k}`:'level k',{'text-anchor':'middle','font-size':13,style:'fill:var(--ink2)'}));
  // the note stands where the outsiders do nothing
  o+=el('rect',{x:352,y:348,width:348,height:76,style:'fill:var(--bg)'});
  para(356,362,['Hana’s unit is selected. It and its ancestors','(filled) are now ordered. Each committee','member computes this from its own graph.','Open units are ordered at a later level.']);
  line(T.lv[1],L[4]+10,T.lv[1],L[4]+12,'k');
  txt(T.start-10,(L[1]+L[4])/2+5,'',{});
  txt(8,L[1]-14,'',{});
  o+=el('path',{d:`M60 ${L[1]-6}H54V${L[4]+6}H60`,class:'c','stroke-width':1});
  o+=el('text',{x:46,y:(L[1]+L[4])/2,'font-size':14,'text-anchor':'middle',transform:`rotate(-90 46 ${(L[1]+L[4])/2})`,style:'fill:var(--com)'},'the committee');
  // who is at work: the map
  const M=[['sql-state',[[112,140],[968,1046]]],['choam',[[140,262],[632,968]]],['ethereal',[[228,632]]],['memberships',[[140,206],[262,590],[706,912]]],['fireflies',[[112,1080]]],['stereotomy',[[134,144],[200,300]]]];
  let y=506;line(0,y-22,1160,y-22,'h');
  txt(0,y-28,'Active modules',{'font-size':15,'font-style':'italic'});
  M.forEach(([n,r])=>{o+=el('a',{href:n==='memberships'?'rings.html':`${n}.html`},el('text',{x:102,y:y+5,'text-anchor':'end','font-size':15},n));
   line(112,y,1080,y,'h');r.forEach(([a,b])=>line(a,y,b,y,'k',{style:`stroke-width:4;stroke:${n.startsWith('ster')?'var(--key)':'var(--ink)'}`,}));y+=21;});
  const nt=(x,i,t,a={})=>{const yy=506+i*21;o+=el('rect',{x:a['text-anchor']?x-6-t.length*5.6:x-4,y:yy-9,width:t.length*5.6+10,height:18,style:'fill:var(--bg)'});txt(x,yy+4.5,t,{'font-size':13.5,style:'fill:var(--ink2)',...a});};
  
  nt(312,5,'member keys: Eve signs, the committee verifies. TLS connections also use them');
  txt(112,y+4,'fireflies maintains the membership list, which every step uses.',{'font-size':14,style:'fill:var(--ink2)'});
  txt(112,y+22,'Not used in this path: gorgoneion (admission), thoth (key histories), delphinius (access control), model (combines the modules into a node).',{'font-size':14,style:'fill:var(--ink2)'});
  line(T.lv[1],166,T.lv[4],166,'k');line(T.lv[1],162,T.lv[1],170,'k');line(T.lv[4],162,T.lv[4],170,'k');
  txt((T.lv[1]+T.lv[4])/2,159,'at least three more levels to decide',{'text-anchor':'middle','font-size':13.5});
 } else {
  const cap=(y,h,ls)=>{o+=el('rect',{x:0,y:y-16,width:390,height:ls.length*18+26,style:'fill:var(--bg)'});txt(4,y,h,{'font-weight':700,'font-size':17});ls.forEach((s,i)=>txt(4,y+19+i*18,s,{'font-size':16}));};
  cap(20,'Submit',['Eve signs the write and sends it to Ben, a member','of the committee (blue).']);
  cap(222,'Order',['Ben includes it in its next unit. Each unit references','units of at least three members on the previous level.','Selecting the ringed unit orders the filled units.']);
  cap(610,'Certify',['All four create the same block and sign it.','Three signatures certify it.']);
  cap(784,'Distribute',['Members check the signatures and forward the block.']);
  cap(948,'Execute',['All ten databases apply the write.']);
  line(T.ex+11,L[0],T.res+6,L[0],'w');o+=el('rect',{x:L[0]+6,y:T.res-6,width:300,height:21,style:'fill:var(--bg)'});txt(L[0]+8,T.res+10,'Eve returns the result to the application',{'font-style':'italic','font-size':15});
 }
 return `<svg viewBox="${tall?'0 0 390 1075':'0 0 1160 664'}" role="img" aria-label="One write, from the application to all ten databases">${o}</svg>`;
}
