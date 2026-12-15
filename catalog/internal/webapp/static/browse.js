(()=>{"use strict";
// One preview per surface. Metadata is already in the server HTML; only settled
// artwork loads, and stale image completions cannot replace the selection.
const controllers=new WeakMap(),remembered=new Map();
// Enter or Down moves from a search to its first result. A debounced request
// may still be pending, so never select a title from the previous query.
let requestedFrom=null;
function currentQuery(input){
  return input.value.trim()===(new URLSearchParams(location.search).get("q")||"").trim();
}
function focusResults(input){
  if(!currentQuery(input)||document.querySelector('#browse-results-shell[aria-busy]'))return;
  requestedFrom=null;
  const target=document.querySelector("#browse-results .card-link,#browse-results .state a");
  if(target){target.focus({preventScroll:true});target.scrollIntoView({block:"nearest"})}
}
// The header stays mounted during boosted navigation. Its transient title
// list never owns focus, changes history or starts a full browse while typing.
const quick=document.getElementById("global-q"),options=document.getElementById("quick-options");
if(quick&&options){
  let timer,request,selected=-1,pendingMove;
  quick.setAttribute("role","combobox");
  quick.setAttribute("aria-autocomplete","list");
  quick.setAttribute("aria-controls",options.id);
  function close(){
    clearTimeout(timer);
    timer=null;
    request?.abort();
    request=null;
    options.hidden=true;
    options.replaceChildren();
    selected=-1;
    pendingMove=null;
    quick.removeAttribute("aria-activedescendant");
    quick.setAttribute("aria-expanded","false");
  }
  function edit(){
    close();
    // A submitted header search targets the entire page. An intervening
    // edit supersedes that request as well as the smaller suggestion read.
    if(document.querySelector('#content[aria-busy]'))window.htmx?.trigger(quick.form,"htmx:abort");
  }
  function move(key){
    const rows=options.children;
    rows[selected]?.setAttribute("aria-selected","false");
    selected=key==="ArrowDown"?(selected+1)%rows.length:(selected>0?selected:rows.length)-1;
    const row=rows[selected];
    row.setAttribute("aria-selected","true");
    quick.setAttribute("aria-activedescendant",row.id);
    row.scrollIntoView({block:"nearest"});
  }
  function lookup(event){
    edit();
    const query=quick.value.trim();
    if(event.isComposing||[...query].length<2)return;
    timer=setTimeout(async()=>{
      timer=null;
      const read=request=new AbortController();
      try{
        const response=await fetch("/actions/search-suggestions?q="+encodeURIComponent(query),{
          credentials:"same-origin",cache:"no-store",redirect:"error",signal:read.signal
        });
        if(!response.ok)return;
        const titles=await response.json();
        if(read.signal.aborted||document.activeElement!==quick||quick.value.trim()!==query||!titles.length)return;
        for(const title of titles){
          const row=document.createElement("div");
          row.id="quick-title-"+options.childElementCount;
          row.setAttribute("role","option");
          row.setAttribute("aria-selected","false");
          row.dir="auto";
          row.textContent=title;
          options.append(row);
        }
        options.hidden=false;
        quick.setAttribute("aria-expanded","true");
        if(pendingMove)move(pendingMove);
      }catch(_){} // Suggestions are optional. Keep the ordinary form usable.
      finally{if(request===read)request=null}
    },200);
  }
  function choose(row){
    quick.value=row.textContent;
    close();
    quick.form.requestSubmit();
  }
  close();
  quick.addEventListener("input",lookup);
  quick.addEventListener("compositionstart",edit);
  quick.addEventListener("compositionend",lookup);
  quick.addEventListener("blur",close);
  quick.form.addEventListener("submit",close);
  window.addEventListener("pagehide",close);
  options.addEventListener("mousedown",event=>event.preventDefault());
  options.addEventListener("click",event=>{
    if(event.target.parentElement===options)choose(event.target);
  });
  quick.addEventListener("keydown",event=>{
    if(event.isComposing||event.defaultPrevented||event.ctrlKey||event.metaKey||event.altKey||event.shiftKey)return;
    const key=({13:"Enter",27:"Escape",38:"ArrowUp",40:"ArrowDown",10009:"Escape"})[event.keyCode]||event.key;
    if(key==="Escape"&&(!options.hidden||timer||request)){event.preventDefault();close();return}
    const rows=options.children;
    if(key==="Enter"){
      event.preventDefault();
      if(!event.repeat){
        if(selected>=0)choose(rows[selected]);else quick.form.requestSubmit();
      }
      return;
    }
    if(key!=="ArrowDown"&&key!=="ArrowUp")return;
    if(options.hidden&&!timer&&!request)return;
    event.preventDefault();
    if(options.hidden)pendingMove=key;else move(key);
  });
}
document.addEventListener("keydown",event=>{
  if(event.defaultPrevented||event.isComposing||event.altKey||event.ctrlKey||event.metaKey||event.shiftKey)return;
  if(event.target.id==="filter-q"&&(event.key==="ArrowDown"||event.keyCode===40||event.key==="Enter"||event.keyCode===13)&&window.htmx){
    event.preventDefault();
    requestedFrom=event.target;
    // Submitting the same form flushes HTMX's typing delay. If this query
    // already left, wait for the original response without restarting it.
    if(document.querySelector('#browse-results-shell[aria-busy]'))return;
    if(requestedFrom.form.dataset.retry||!currentQuery(requestedFrom)){
      requestedFrom.form.requestSubmit();
      return;
    }
    focusResults(requestedFrom);
  }
});
for(const name of ["htmx:sendError","htmx:timeout"])document.addEventListener(name,event=>{
  if(event.detail.target?.id==="browse-results-shell")event.detail.elt.dataset.retry="true";
});
document.addEventListener("focusout",event=>{if(event.target===requestedFrom)requestedFrom=null});
document.addEventListener("input",event=>{
  requestedFrom=null;
  const input=event.target;
  if(input.id==="filter-q"){
    // Abort on edit, before the next 200 ms delay. Otherwise the old
    // response can replace the grid while the viewer is still typing.
    if(document.querySelector('#browse-results-shell[aria-busy]')){
      input.form.dataset.retry="true";
      window.htmx?.trigger(input.form,"htmx:abort");
    }
    const hints=document.querySelector(".browse-suggestions");
    if(hints)hints.hidden=!currentQuery(input);
  }
});
document.addEventListener("click",event=>{
  const choice=event.target.closest("a[data-suggestion]");
  const input=choice&&document.getElementById("filter-q");
  if(!input||!window.htmx||event.defaultPrevented||event.button||event.altKey||event.ctrlKey||event.metaKey||event.shiftKey)return;
  event.preventDefault();
  input.value=choice.dataset.suggestion;
  input.focus({preventScroll:true});
  requestedFrom=input;
  delete input.form.dataset.retry;
  // Submit once without also scheduling the debounced typing request.
  input.form.requestSubmit();
});
// The same category ID can mean different things for a movie and a channel.
// Clear it before HTMX serializes the form, even during a type change in flight.
document.addEventListener("change",event=>{
  if(event.target.id==="filter-type")document.getElementById("filter-category").value="";
},true);
document.addEventListener("htmx:configRequest",event=>{
  const {target,elt,headers,triggeringEvent}=event.detail;
  if(target?.id!=="browse-results-shell")return;
  if(triggeringEvent?.target?.id==="filter-q"&&
     (triggeringEvent.isComposing||(!elt.dataset.retry&&currentQuery(triggeringEvent.target)))){
    event.preventDefault();
    return;
  }
  const type=elt.querySelector("#filter-type");
  delete elt.dataset.retry;
  if(!type||type.value===target.dataset.type)headers["X-OpenIPTV-Results-Only"]="true";
});
document.addEventListener("htmx:afterSwap",event=>{
  const id=event.detail.target?.id;
  if(id==="content"&&quick&&event.detail.requestConfig?.elt===quick.form){
    const input=document.getElementById("filter-q");
    if(input?.value)focusResults(input);
  }
  if(id==="guide-schedule"&&event.detail.requestConfig?.elt?.id==="guide-search"){
    const picker=document.getElementById("guide-channel");
    const selected=picker?.querySelector("option[selected]");
    if(selected)picker.value=selected.value;
  }
  if(id!=="browse-results-shell")return;
  const category=document.getElementById("filter-category");
  const shell=document.getElementById(id);
  if(!category||!shell)return;
  const query=new URLSearchParams(location.search);
  category.value=query.get("category_id")||"";
  if(category.selectedIndex<0)category.selectedIndex=0;
  category.disabled=category.options.length<2;
  category.closest("label").hidden=category.disabled;
  const input=document.getElementById("filter-q");
  input.placeholder=shell.dataset.findHint;
  if(requestedFrom===input&&document.activeElement===input)focusResults(input);
  const tv=document.querySelector('form[action="/actions/tv"] input[name="query"]');
  if(tv&&tv!==document.activeElement&&tv.value===tv.defaultValue)tv.value=tv.defaultValue=input.value;
});
function create(root){
  const preview=root.querySelector(".browse-preview");if(!preview)return null;
  const key=root.dataset.browseKey,art=preview.querySelector(".preview-art");
  let selected=null,timer=0,revision=0,pending=null;
  const cards=()=>[...root.querySelectorAll(".card")];
  function cancel(){clearTimeout(timer);revision++;if(pending){pending.onload=pending.onerror=null;pending=null}}
  function present(card){
    cancel();const token=revision,link=card.querySelector(".card-link"),title=card.querySelector("h3").textContent;
    // Selection is useful immediately even when the provider artwork stalls.
    art.querySelector("img")?.remove();
    preview.className=`browse-preview tone-${[...card.classList].find(c=>/^tone-\d+$/.test(c))?.slice(5)||0}`;
    preview.dataset.previewId=card.dataset.cardId;
    preview.dataset.previewKind=card.dataset.previewKind||"";
    preview.dataset.previewActivity=card.dataset.activity||"";
    preview.querySelector("[data-preview-title]").textContent=title;
    preview.querySelector("[data-preview-fallback]").textContent=card.dataset.previewMonogram||"•";
    preview.querySelector("[data-preview-meta]").textContent=card.dataset.previewMetadata||"";
    preview.querySelector("[data-preview-description]").textContent=card.dataset.previewPlot||"";
    const open=preview.querySelector("[data-preview-open]");open.href=link.href;
    open.textContent=["LIVE","EPISODE"].includes(card.dataset.previewKind)?"Watch now":"View details";
    const details=preview.querySelector("[data-preview-details-link]");
    if(details){
      const detailsHref=card.dataset.previewDetails||"";
      if(detailsHref){
        details.href=detailsHref;
        details.hidden=false;
        details.setAttribute("aria-label",card.dataset.previewKind==="EPISODE"?`Series details for ${title}`:`Details for ${title}`);
      }else{
        details.removeAttribute("href");
        details.hidden=true;
      }
    }
    const source=card.dataset.previewImage;
    if(!source)return;
    const image=new Image();pending=image;
    image.onload=()=>{
      if(token!==revision||!root.isConnected||!card.isConnected)return;
      pending=null;image.alt="";image.width=640;image.height=360;image.decoding="async";
      art.appendChild(image);
    };
    image.onerror=()=>{if(token===revision)pending=null};
    image.src=`${source}?w=640`;
  }
  function select(card,immediate=false){
    if(!card||!root.contains(card))return;
    if(selected===card){if(immediate&&preview.dataset.previewId!==card.dataset.cardId)present(card);return}
    cancel();selected?.removeAttribute("data-selected");selected=card;card.dataset.selected="true";
    remembered.set(key,card.dataset.cardId);
    if(immediate)present(card);else timer=setTimeout(()=>present(card),180);
  }
  root.addEventListener("pointerover",event=>{
    if(event.pointerType!=="mouse")return;
    const rect=preview.getBoundingClientRect();
    if(!rect.height||rect.bottom<=64||rect.top>=window.innerHeight)return;
    const link=event.target.closest(".card-link");if(link&&!link.contains(event.relatedTarget))select(link.closest(".card"));
  });
  root.addEventListener("focusin",event=>{
    const card=event.target.closest(".card");
    if(card)select(card);
    // Arriving at a preview action before the artwork delay expires must
    // still activate the just-selected title.
    else if(preview.contains(event.target))select(selected,true);
  });
  root.addEventListener("click",event=>{
    const trigger=event.target.closest(".card-preview");if(!trigger)return;
    select(trigger.closest(".card"),true);
    const rect=preview.getBoundingClientRect();
    if(rect.top<64||rect.bottom>window.innerHeight)preview.scrollIntoView({block:"start",behavior:"auto"});
  });
  const refresh=()=>{
    const stateId=history.state?.place?.preview;
    const all=cards(),retained=all.find(card=>card.dataset.cardId===(stateId||remembered.get(key)))||all[0];
    if(!retained){cancel();selected=null;preview.hidden=true;return}preview.hidden=false;
    if(selected?.isConnected)return;
    if(preview.dataset.previewId===retained.dataset.cardId){selected=retained;retained.dataset.selected="true";remembered.set(key,retained.dataset.cardId)}else select(retained,true);
  };
  root.addEventListener("openiptv:browse-mutated",refresh);
  return {refresh,destroy:cancel};
}
// Use the same card moves on desktop and TV before remote.js handles general
// page geometry. Horizontal moves only need to inspect the adjacent card.
document.addEventListener("keydown",event=>{
  if(event.defaultPrevented||event.altKey||event.ctrlKey||event.metaKey||event.shiftKey||!event.target.matches(".card-link"))return;
  const root=event.target.closest(".browse-layout");
  const key=({37:"ArrowLeft",38:"ArrowUp",39:"ArrowRight",40:"ArrowDown"})[event.keyCode]||event.key;
  if(!root||!["ArrowLeft","ArrowRight","ArrowUp","ArrowDown"].includes(key))return;
  const card=event.target.closest(".card"),box=card.getBoundingClientRect();
  let target=null;
  if(key==="ArrowLeft"||key==="ArrowRight"){
    const next=key==="ArrowRight"?card.nextElementSibling:card.previousElementSibling;
    if(next&&Math.abs(next.getBoundingClientRect().top-box.top)<box.height/2)target=next.querySelector(".card-link");
  }else{
    const sign=key==="ArrowUp"?-1:1;
    let best=Infinity;
    for(const item of root.querySelectorAll(".card")){
      if(item===card)continue;
      const rect=item.getBoundingClientRect(),dy=(rect.top-box.top)*sign;
      if(!rect.width||dy<box.height/2)continue;
      const score=dy+Math.abs(rect.left-box.left)*3;
      if(score<best){best=score;target=item.querySelector(".card-link")}
    }
    if(!target&&sign<0)target=document.getElementById("filter-q");
  }
  if(target){event.preventDefault();target.focus({preventScroll:true});target.scrollIntoView({block:"nearest",inline:"nearest"})}
},true);
function init(){for(const root of document.querySelectorAll(".browse-layout")){let controller=controllers.get(root);if(!controller){controller=create(root);if(controller)controllers.set(root,controller)}controller?.refresh()}}
document.addEventListener("htmx:afterSwap",init);
document.addEventListener("htmx:beforeCleanupElement",event=>{controllers.get(event.detail.elt)?.destroy()});
window.addEventListener("pageshow",init);
if(document.readyState==="loading")document.addEventListener("DOMContentLoaded",init,{once:true});else init();
})();
