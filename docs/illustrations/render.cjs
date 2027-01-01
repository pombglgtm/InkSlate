// Usage: node render.cjs [01 02 …] — requires a local Playwright and Chromium.
const { chromium } = require('playwright');
const {pathToFileURL} = require('node:url');
const path = require('node:path');
const fs = require('node:fs');
async function main(){
  const out = path.resolve(__dirname, '../images/v1.2.0');
  const uri = pathToFileURL(path.join(__dirname, 'index.html')).href;
  const browser = await chromium.launch({headless:true,executablePath:process.env.INK_BROWSER || undefined,
    args:['--disable-background-networking','--force-color-profile=srgb']});
  try {
    const page = await browser.newPage({viewport:{width:1536,height:864},deviceScaleFactor:2,offline:true});
    const errors=[];
    page.on('pageerror',e=>errors.push(e.message));
    await page.goto(uri+'?export');
    if (errors.length) throw Error(errors.join('\n'));
    const names = await page.evaluate(()=>Object.keys(art).sort());
    const requested = process.argv.slice(2);
    if(requested.some(id=>!names.some(name=>name.startsWith(id)))) throw Error('Unknown illustration');
    fs.mkdirSync(out,{recursive:true});
    for (const name of names){
      if (requested.length && !requested.some(id=>name.startsWith(id))) continue;
      await page.goto(uri+'?id='+name+'&export');
      await page.evaluate(()=>document.fonts.ready);
      if(errors.length) throw Error(errors.join('\n'));
      const target=page.locator('main > svg');
      const bounds=await target.boundingBox();
      if(!bounds || bounds.width!==1536 || bounds.height!==864) throw Error('Unexpected viewport');
      const overflow=await page.locator('svg text').evaluateAll(nodes=>nodes.filter(n=>{
        const b=n.getBoundingClientRect();return b.left<0||b.top<0||b.right>1536||b.bottom>864;
      }).map(n=>n.textContent));
      if(overflow.length)throw Error(name+' text outside canvas '+overflow.join(', '));
      const png=await target.screenshot({type:'png',scale:'device'});
      if(png.readUInt32BE(16)!==3072 || png.readUInt32BE(20)!==1728) throw Error('Unexpected PNG size');
      fs.writeFileSync(path.join(out,name+'.png'),png);
      console.log(name,png.length);
    }
  } finally { await browser.close(); }
}
main().catch(e=>{console.error(e);process.exitCode=1});
