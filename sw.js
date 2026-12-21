/* Coffy 1.56.0 — fonctionnement hors ligne. Aucune donnée personnelle ne passe par ce fichier : elles restent dans le stockage du téléphone. */
const CACHE='coffy-1.56.0-770ed8eb83',FILES=["./", "index.html", "app.enc", "manifest.webmanifest", "pdf.min.mjs", "pdf.worker.min.mjs", "apple-touch-icon.png", "favicon-64.png", "icon-192.png", "icon-512.png", "icon-maskable-512.png"];
self.addEventListener('install',e=>{e.waitUntil(caches.open(CACHE).then(c=>c.addAll(FILES)).then(()=>self.skipWaiting()))});
self.addEventListener('activate',e=>{e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k.startsWith('coffy-')&&k!==CACHE&&k!=='coffy-fonts').map(k=>caches.delete(k)))).then(()=>self.clients.claim()))});
self.addEventListener('fetch',e=>{const r=e.request;if(r.method!=='GET')return;const u=new URL(r.url);
  if(u.origin===location.origin){
    /* page : réseau d'abord (mises à jour), cache si hors ligne ; autres fichiers : cache d'abord */
    if(r.mode==='navigate'||u.pathname.endsWith('/app.enc')){const key=r.mode==='navigate'?'index.html':'app.enc';e.respondWith(fetch(r).then(res=>{if(res.ok){const c=res.clone();caches.open(CACHE).then(x=>x.put(key,c))}return res}).catch(()=>caches.match(key)));return}
    e.respondWith(caches.match(r).then(m=>m||fetch(r)));return}
  if(/^fonts\.(googleapis|gstatic)\.com$/.test(u.hostname))e.respondWith(caches.open('coffy-fonts').then(c=>c.match(r).then(m=>m||fetch(r).then(res=>{if(res.ok||res.type==='opaque')c.put(r,res.clone());return res}))))});
