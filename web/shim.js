/* Pont entre l'interface web et Android : remplace window.claude (claude.ai) par l'application. */
(function(){
  "use strict";
  window.__app = true;
  const B = window.Android;
  const pending = {};
  let seq = 0;
  window.__bridge = {
    done(id, ok, json){ const p=pending[id];
      if(!p){ // réponse d'une génération lancée avant la réouverture de l'application
        if(window.__onOrphanGeneration){ let v; try{ v=JSON.parse(json); }catch(e){ v=json; } window.__onOrphanGeneration(ok, v); }
        return; } delete pending[id]; let v; try{ v=JSON.parse(json); }catch(e){ v=json; } ok?p.resolve(v):p.reject(v); },
    progress(id, n){ const p=pending[id]; if(p&&p.onProgress) p.onProgress(n); },
    changed(){ emit(); }
  };
  function call(fn){ const id="r"+(++seq); return {id, promise:new Promise((resolve,reject)=>{ pending[id]={resolve,reject}; try{ fn(id); }catch(e){ delete pending[id]; reject({code:"error",message:String(e)}); } })}; }

  // ---------- Base de données locale ----------
  const subs = new Set(); // {kind:"col"|"doc", path, next}
  const parse = (s)=>{ try{ return JSON.parse(s); }catch(e){ return null; } };
  const docSnap = (id, data)=>({ id, exists: data!=null, data: ()=> data==null?undefined:data, metadata:{fromCache:false,hasPendingWrites:false} });
  function colSnap(path){
    const rows = parse(B.dbList(path)) || [];
    const docs = rows.map(r=>docSnap(r.id, r.data));
    return { docs, size: docs.length, empty: !docs.length, docChanges:()=>[], metadata:{fromCache:false,hasPendingWrites:false} };
  }
  function emit(){ setTimeout(()=>{ subs.forEach(s=>{ try{ s.next(s.kind==="col"?colSnap(s.path):docSnap(s.path.split("/").pop(), parse(B.dbGet(s.path)))); }catch(e){} }); },0); }
  function docRef(path){
    return {
      id: path.split("/").pop(), path,
      get: async()=>docSnap(path.split("/").pop(), parse(B.dbGet(path))),
      set: async(data)=>{ B.dbSet(path, JSON.stringify(data)); emit(); },
      update: async(data)=>{ const cur=parse(B.dbGet(path)); if(cur==null) throw {code:"not_found",message:"Document absent"}; B.dbSet(path, JSON.stringify({...cur,...data})); emit(); },
      delete: async()=>{ B.dbDelete(path); emit(); },
      onSnapshot(next, error){ const s={kind:"doc",path,next}; subs.add(s); setTimeout(()=>{ try{ next(docSnap(path.split("/").pop(), parse(B.dbGet(path)))); }catch(e){ error&&error({code:"unavailable",message:String(e)}); } },0); return ()=>subs.delete(s); },
      collection: (sub)=>colRef(path+"/"+sub)
    };
  }
  function colRef(path){
    return {
      path,
      doc: (id)=>docRef(path+"/"+(id||Math.random().toString(36).slice(2,12))),
      add: async(data)=>{ const id=B.dbAdd(path, JSON.stringify(data)); emit(); return docRef(path+"/"+id); },
      get: async()=>colSnap(path),
      onSnapshot(next, error){ const s={kind:"col",path,next}; subs.add(s); setTimeout(()=>{ try{ next(colSnap(path)); }catch(e){ error&&error({code:"unavailable",message:String(e)}); } },0); return ()=>subs.delete(s); },
      where(){ return this; }, orderBy(){ return this; }, limit(){ return this; }
    };
  }
  const db = { doc: docRef, collection: colRef };

  // ---------- Claude ----------
  async function toJpeg(blob){
    const bmp = await createImageBitmap(blob);
    const max = 1600, k = Math.min(1, max/Math.max(bmp.width,bmp.height));
    const c = document.createElement("canvas"); c.width=Math.round(bmp.width*k); c.height=Math.round(bmp.height*k);
    c.getContext("2d").drawImage(bmp,0,0,c.width,c.height);
    const url = c.toDataURL("image/jpeg",0.85);
    return { mediaType:"image/jpeg", data:url.slice(url.indexOf(",")+1) };
  }
  async function sample(input, opts){
    opts = opts||{};
    const messages = typeof input==="string" ? [{role:"user",content:input}] : input;
    const imgs = [];
    for(const b of Array.from(opts.images||[]).slice(0,8)) imgs.push(await toJpeg(b));
    const c = call((id)=>B.sample(id, JSON.stringify({messages, images:imgs, maxEuros: opts.maxEuros||0.30, kind: opts.kind||"cours"})));
    if(opts.onText) pending[c.id].onProgress=(n)=>{ try{ opts.onText({text:{length:n}, delta:""}); }catch(e){} };
    const r = await c.promise;
    return { text:r.text, truncated:!!r.truncated, coutEuros:r.coutEuros, modelTierApplied:"complex" };
  }
  sample.json = async(input, opts)=>JSON.parse((await sample(input, opts)).text);
  sample.limits = async()=>({ maxPromptBytes: 900000, images:{ maxCount:8, maxInputBytes:20000000, mediaTypes:["image/jpeg","image/png","image/webp","image/heic"] } });

  // ---------- Voix ----------
  const tts = {
    speak(text, o){ const c=call((id)=>B.ttsSpeak(id, String(Array.isArray(text)?text.map(l=>l.text).join(". "):text), (o&&o.rate)||0.9)); return c.promise; },
    stop(){ B.ttsStop(); },
    onState(){ return ()=>{}; }
  };

  const user = { isOwner: async()=>true, canEdit: async()=>true, can: async()=>true, id: async()=>"appareil", me: async()=>({id:"appareil",name:"",email:null}) };

  window.__appSync = {
    status: ()=>parse(B.syncStatus()) || {},
    configure: (cfg)=>call((id)=>B.syncConfigure(id, JSON.stringify(cfg))).promise,
    now: ()=>call((id)=>B.syncNow(id)).promise,
    setNotifs: (on)=>B.setNotifEnabled(!!on),
    // Projet Firebase de la famille, pré-rempli (une clé web Firebase n'est pas secrète : la protection vient des règles Firestore).
    defaults: { projectId: "cours6-a8048", webKey: "AIzaSyDcqltHUSQuREmICe3wkvwLF4XD1OaYwl8" }
  };
  // Pas de « sample » : l'application ne crée plus de cours (tout se crée sur la page web).
  const caps = { db, user, tts };
  window.claude = { use: async(name)=> (B && caps[name]) || null };
})();
