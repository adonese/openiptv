(()=>{"use strict";
document.documentElement.classList.remove("no-js");
document.addEventListener("error",event=>{if(event.target.tagName==="IMG")event.target.hidden=true},true);
const visible=element=>!!element&&element.getClientRects().length>0;
document.addEventListener("keydown",event=>{
  if(event.key!=="/"||event.defaultPrevented||document.fullscreenElement||document.querySelector("dialog[open]")||event.ctrlKey||event.metaKey||event.altKey||event.target.isContentEditable||/INPUT|TEXTAREA|SELECT/.test(event.target.tagName))return;
  const pageSearch=[...document.querySelectorAll('#content input[type="search"]:not([name="query"])')].find(visible);
  const input=pageSearch||[...document.querySelectorAll('input[type="search"]')].find(visible);
  if(input){event.preventDefault();input.focus();input.select?.();return}
  if(document.querySelector(".compact-search")){event.preventDefault();location.assign("/search")}
});
document.addEventListener("htmx:configRequest",event=>{const token=event.detail.elt?.closest("form")?.querySelector('[name="csrf"]')?.value;if(token)event.detail.headers["X-CSRF-Token"]=token});
document.addEventListener("htmx:beforeRequest",()=>{document.getElementById("flash")?.replaceChildren()});
// Track active XHRs per swappable target using loadend so aborted or errored requests whose trigger
// element was detached cannot strand aria-busy="true".
const busyTargets=new Map(),busyIDs=new Set(["content","browse-results-shell","guide-schedule","episodes-shell","sports-results","source-options","source-list"]);
const clearBusy=(target,xhr)=>{const set=busyTargets.get(target);if(!set)return;set.delete(xhr);if(!set.size){busyTargets.delete(target);target.removeAttribute("aria-busy")}};

// The referrer is origin-only and changes when switching episodes. Where
// available, use the browser's actual same-origin predecessor instead.
function previousPage(){
  const nav=window.navigation;
  const url=nav?.currentEntry?nav.entries()[nav.currentEntry.index-1]?.url:document.referrer;
  if(!url)return null;
  const previous=new URL(url);
  return previous.origin===location.origin&&!previous.pathname.startsWith("/auth/")?previous:null;
}
const canGoBack=()=>history.length>1&&(history.state?.internal===true||!!previousPage());
// Details and Back can show a rating saved from another edition or screen.
// Leave the controls mounted, and never supersede a more recent press.
let ratingRead;
function refreshRating(){
  ratingRead?.abort();
  const form=document.querySelector("form[data-rating-id]");
  if(!form)return;
  const request=ratingRead=new AbortController();
  form.addEventListener("submit",()=>request.abort(),{once:true,signal:request.signal});
  fetch("/actions/preferences/"+encodeURIComponent(form.dataset.ratingId)+"?fields=rating",{
    credentials:"same-origin",cache:"no-store",redirect:"error",signal:request.signal
  }).then(reply=>reply.ok?reply.json():null).then(data=>{
    if(!data||request.signal.aborted||!form.isConnected)return;
    for(const choice of form.querySelectorAll("button[data-rating]")){
      const pressed=choice.dataset.rating===data.rating;
      choice.value=pressed?"clear_rating":choice.dataset.rating;
      choice.setAttribute("aria-pressed",String(pressed));
    }
  }).catch(()=>{});
}
window.__openiptvCanGoBack=canGoBack;
// HTMX normally overwrites history.state with {htmx:true} on departure AND on
// popstate. Own the writes, retaining HTMX's private, cache-free history reload.
// Store a control and its offsets only. No markup, form values or stream URLs.
const sections={"/":"Home","/search":"Search results","/live":"Live TV","/movies":"Movies","/series":"Series","/favorites":"Favorites","/guide":"Guide","/sports":"Sport"};
const contentLinks=()=>Array.from(document.querySelectorAll("#content a[href]"));
function savePlace(link){
  const search=link?.matches(".quick-search,.compact-search");
  const nav=link?.matches(".topbar a")?link.pathname:undefined;
  const card=link?.closest("[data-card-id]"),track=card?.closest(".rail-track");
  const selected=card||document.querySelector(".card[data-selected]");
  const place={y:Math.round(scrollY),index:card||search||nav?undefined:contentLinks().indexOf(link),search,nav,
    play:link?.dataset.playId,
    card:card?.dataset.cardId,details:link?.matches(".card-details"),
    rail:track?.parentElement.getAttribute("aria-labelledby"),left:track?.scrollLeft,
    preview:selected?.dataset.cardId};
  history.replaceState({...history.state,htmx:true,place},"");
  history.scrollRestoration="manual";
}
function returnLink(){
  const place=history.state?.place;
  if(!place)return null;
  if(place.search)return [...document.querySelectorAll("#global-q,.compact-search")].find(visible);
  if(place.nav)return [...document.querySelectorAll(".topbar a")].find(node=>node.pathname===place.nav&&visible(node))||document.querySelector(".nav-more");
  if(!place.card){
    const links=contentLinks();
    return (place.play&&links.find(node=>node.dataset.playId===place.play))||links[place.index];
  }
  const cards=Array.from(document.querySelectorAll("[data-card-id]"));
  const matches=cards.filter(node=>node.dataset.cardId===place.card);
  const card=matches.find(node=>node.closest(".rail")?.getAttribute("aria-labelledby")===place.rail)||matches[0];
  return card?.querySelector(place.details?".card-details":".card-link");
}
document.addEventListener("htmx:beforeHistoryUpdate",event=>{
  const {history:change,requestConfig}=event.detail;
  const url=new URL(change.path,location.href);
  if(url.origin!==location.origin)return;
  if(change.type==="push"&&url.href!==location.href){
    savePlace(requestConfig.elt);
    history.pushState({htmx:true,internal:true,from:sections[location.pathname]},"",url);
  }else{
    history.replaceState({...history.state,htmx:true,place:null},"",url);
  }
});
// Boosted links snapshot their href at initialization. The preview changes its
// destination with the selected card, so read it again at activation.
document.addEventListener("htmx:configRequest",event=>{
  const link=event.detail.elt;
  if(link.matches("[data-preview-open],[data-preview-details-link]"))event.detail.path=link.pathname+link.search;
  if(link.matches("[data-source-choice]")){
    const season=document.getElementById("season-select")?.value||new URLSearchParams(location.search).get("season");
    if(season&&/^\d+$/.test(season))event.detail.path=link.pathname+"?season="+season;
  }
});
let pendingPage;
const pendingRemovals=new WeakMap(),pendingCardFocus=new WeakMap();
document.addEventListener("htmx:beforeRequest",event=>{
  const target=event.detail.target,xhr=event.detail.xhr,elt=event.detail.elt;
  if(event.detail.requestConfig.verb==="get"&&busyIDs.has(target?.id)){
    // A slow filter or an earlier route must not change the URL after the
    // viewer has left it. Only reads participate, never account mutations.
    if(target.id!=="content"&&pendingPage){event.preventDefault();return}
    for(const [node,requests] of busyTargets){
      if(node!==target&&target.id!=="content")continue;
      for(const request of requests)if(request.openiptvRead)request.abort();
    }
    xhr.openiptvRead=true;
    if(target.id==="content"){
      if(elt.matches("a[href]")&&elt.origin===location.origin&&elt.pathname.startsWith("/watch/")){
        // Inline playback needs the player document's media policy. Skip the
        // extra fragment request and redirect, including for a mixed preview.
        event.preventDefault();
        savePlace(elt);
        location.assign(elt.href);
        return;
      }
      pendingPage=xhr;
      xhr.addEventListener("loadend",()=>{if(pendingPage===xhr)pendingPage=null},{once:true});
    }
  }
  if(target&&busyIDs.has(target.id)&&xhr){
    let set=busyTargets.get(target);if(!set){set=new Set();busyTargets.set(target,set)}
    set.add(xhr);target.setAttribute("aria-busy","true");
    xhr.addEventListener("loadend",()=>clearBusy(target,xhr),{once:true});
  }
  const favAction=elt?.closest?.(".card-action");
  if(favAction&&xhr){
    const card=favAction.closest("[data-card-id]"),grid=card?.parentElement;
    const isRemove=elt.closest("form")?.querySelector('[name="context"]')?.value==="favorites"&&elt.closest("form")?.querySelector('[name="action"]')?.value==="remove";
    const focused=favAction.contains(document.activeElement);
    if(isRemove&&card&&grid){
      const siblings=[...grid.querySelectorAll(":scope > .card")];
      pendingRemovals.set(xhr,{kind:"favorites",node:card,grid,index:siblings.indexOf(card),focused});
    }else if(card&&focused){
      pendingCardFocus.set(xhr,{card});
    }
  }
  const hideForm=elt?.closest?.('.provider-list form[action^="/actions/hide/"]');
  if(hideForm&&xhr){
    const article=hideForm.closest("article"),list=article?.closest(".provider-list");
    if(article&&list){
      const siblings=[...list.querySelectorAll(":scope > article")];
      pendingRemovals.set(xhr,{kind:"hidden",node:article,list,index:siblings.indexOf(article),focused:article.contains(document.activeElement)});
    }
  }
  if(xhr&&(pendingRemovals.has(xhr)||pendingCardFocus.has(xhr))){
    xhr.addEventListener("loadend",()=>{
      const removal=pendingRemovals.get(xhr);pendingRemovals.delete(xhr);
      if(!removal||xhr.status<200||xhr.status>=300||xhr.responseText.trim())return;
      setTimeout(()=>{
        if(removal.node.isConnected)return;
        if(removal.kind==="favorites"&&removal.grid.isConnected){
          const cards=[...removal.grid.querySelectorAll(":scope > .card")];
          removal.grid.closest(".browse-layout")?.dispatchEvent(new CustomEvent("openiptv:browse-mutated"));
          if(!cards.length){
            const section=document.createElement("section");section.className="state";
            const h2=document.createElement("h2");h2.textContent="No favorites yet";
            const p=document.createElement("p");p.textContent="Save channels, movies and series to find them quickly here.";
            const actions=document.createElement("div");actions.className="state-actions";
            const link=document.createElement("a");link.className="button primary";link.href="/";link.textContent="Browse home";
            actions.append(link);section.append(h2,p,actions);removal.grid.replaceChildren(section);
            if(removal.focused)link.focus({preventScroll:true});
          }else if(removal.focused&&(!document.activeElement||document.activeElement===document.body)){
            cards[Math.min(removal.index,cards.length-1)].querySelector(".card-link")?.focus({preventScroll:true});
          }
        }else if(removal.kind==="hidden"&&removal.list.isConnected){
          const rows=[...removal.list.querySelectorAll(":scope > article")];
          if(!rows.length){
            const section=document.createElement("section");section.className="state";
            const h2=document.createElement("h2");h2.textContent="No hidden channels on this page";
            const p=document.createElement("p");p.textContent="Channels you hide from a channel’s details appear here.";
            section.append(h2,p);removal.list.replaceWith(section);
            if(removal.focused)document.querySelector('#content a[href="/settings"]')?.focus({preventScroll:true});
          }else if(removal.focused&&(!document.activeElement||document.activeElement===document.body)){
            rows[Math.min(removal.index,rows.length-1)].querySelector("button")?.focus({preventScroll:true});
          }
        }
      },0);
    },{once:true});
  }
});
document.addEventListener("htmx:afterRequest",event=>{if(event.detail.target&&event.detail.xhr)clearBusy(event.detail.target,event.detail.xhr)});
document.addEventListener("htmx:beforeSwap",event=>{const response=event.detail.xhr,type=(response.getResponseHeader("Content-Type")||"").toLowerCase();if(response.status>=400&&response.status<600&&type.startsWith("text/html")&&!response.getResponseHeader("HX-Redirect")){event.detail.shouldSwap=true;event.detail.isError=false}});
const syncNav=()=>{
  const path=location.pathname;
  const isSettings=path==="/settings"||path.startsWith("/settings/")||path==="/providers"||path.startsWith("/providers/")||path==="/hidden-channels"||path.startsWith("/hidden-channels/");
  document.querySelectorAll(".primary-nav a,.compact-search,.topbar .avatar").forEach(link=>{
    const href=link.getAttribute("href");
    const active=href==="/"?path==="/":href==="/settings"?isSettings:path===href||path.startsWith(`${href}/`);
    if(active)link.setAttribute("aria-current","page");else link.removeAttribute("aria-current");
  });
  const globalQ=document.getElementById("global-q");
  if(globalQ&&document.activeElement!==globalQ){
    globalQ.value=path==="/search"?new URLSearchParams(location.search).get("q")||"":"";
  }
  const allowBack=canGoBack();
  const back=document.querySelector(".detail-back a"),previous=back&&previousPage();
  const section=history.state?.from||(window.navigation?.currentEntry&&sections[previous?.pathname]);
  if(back&&allowBack&&section){
    back.dataset.back="";
    back.querySelector("span").textContent=section;
    if(previous&&sections[previous.pathname]===section)back.href=previous.href;
  }
  document.querySelectorAll("[data-back-optional]").forEach(button=>{button.hidden=!allowBack});
};
document.addEventListener("htmx:afterSwap",event=>{
  if(event.detail.target?.id==="source-list"&&document.activeElement===document.body){
    document.querySelector(".source-picker[open] #source-list a")?.focus();
  }
  if(event.detail.target?.id==="browse-results-shell")syncNav();
  if(event.detail.target?.id!=="content")return;
  refreshRating();
  syncNav();
  const hash=location.hash.length>1?location.hash.slice(1):"";
  let anchor=null;
  if(hash){try{anchor=document.getElementById(decodeURIComponent(hash))}catch(_){anchor=document.getElementById(hash)}}
  if(anchor){
    anchor.scrollIntoView({block:"start",behavior:"auto"});
    if(anchor.tabIndex<0)anchor.setAttribute("tabindex","-1");
    anchor.focus({preventScroll:true});
    return;
  }
  const tv=document.documentElement.classList.contains("tv-navigation");
  window.scrollTo(0,0);
  const auto=!tv&&[...event.detail.target.querySelectorAll("[data-initial-focus],.detail-page .hero-actions .primary")].find(visible);
  (auto||event.detail.target).focus({preventScroll:true});
});
window.addEventListener("popstate",syncNav);
window.addEventListener("pageshow",()=>{
  refreshRating();
  syncNav();
  const place=history.state?.place;
  // WebKit runs native autofocus after pageshow, which otherwise overrides
  // the card and scroll position we restore when leaving a title.
  if(!place&&document.activeElement===document.body){
    const retry=document.querySelector(".player-retry:not([hidden]) button");
    (retry||document.querySelector("[data-initial-focus],.player-shell video[controls]"))?.focus({preventScroll:true});
  }
  if(!place)return;
  const link=returnLink(),track=link?.closest(".rail-track");
  if(visible(link))link.focus({preventScroll:true});
  // Browser form/scroll restoration can run after pageshow. Reapply the offsets
  // on the next frame, without overriding a subsequent navigation.
  const restoreScroll=()=>{
    if(!history.state?.place||link&&!link.isConnected)return;
    if(track)track.scrollLeft=place.left;
    window.scrollTo(0,place.y);
    if(visible(link)&&!place.search){
      const box=link.getBoundingClientRect();
      if(box.bottom<=64||box.top>=innerHeight)link.scrollIntoView({block:"nearest",inline:"nearest"});
    }
  };
  const pending=new AbortController();
  for(const event of ["pointerdown","wheel","keydown","pagehide"])
    window.addEventListener(event,()=>pending.abort(),{capture:true,passive:true,signal:pending.signal});
  requestAnimationFrame(()=>{
    if(pending.signal.aborted)return;
    restoreScroll();
    // Offscreen shelves can replace their estimated size after the first
    // scroll. Let anchoring settle for a distinct frame, even on a font cache hit.
    Promise.resolve(document.fonts?.ready).then(()=>requestAnimationFrame(()=>{
      if(!pending.signal.aborted)restoreScroll();
      pending.abort();
    }));
  });
});
if(document.readyState==="loading")document.addEventListener("DOMContentLoaded",syncNav,{once:true});else syncNav();
document.addEventListener("click",event=>{
  if(event.defaultPrevented||event.button||event.metaKey||event.ctrlKey||event.shiftKey||event.altKey)return;
  const link=event.target.closest?.("a,button[data-back]");
  if(!link)return;
  const sameDetails=link.matches(".player-actions a:not(.player-ep-nav)")&&previousPage()?.pathname===link.pathname;
  if(sameDetails||(link.hasAttribute("data-back")&&canGoBack())){
    event.preventDefault();history.back();
  }
  else if(link.matches(".player-ep-nav,.player-back,.player-actions a,.detail-back a")){
    // Next/Previous are a single playback session. Back should never relaunch
    // the episode the viewer just left.
    event.preventDefault();location.replace(link.href);
  }else if(link.matches('.hero-actions a[href="#episodes"]')){
    event.preventDefault();
    document.querySelector("#episodes")?.scrollIntoView({block:"start"});
    document.querySelector("#season-select,#episodes-shell a")?.focus({preventScroll:true});
  }
});
document.addEventListener("keydown",event=>{
  if(event.key!=="Escape"||event.defaultPrevented||event.isComposing||event.repeat||document.fullscreenElement||
    event.target.isContentEditable||event.target.matches("input,textarea,select")||
    document.querySelector("dialog[open],.more-menu.is-open")||supportsPopover&&document.getElementById("more-menu")?.matches(":popover-open"))return;
  const sources=event.target.closest(".source-picker[open]");
  if(sources){event.preventDefault();sources.open=false;sources.querySelector("summary").focus();return}
  const back=document.querySelector(".player-back,.detail-back a,[data-back-optional]:not([hidden])");
  if(back){event.preventDefault();back.click()}
});
// The phone's More menu is a popover; close it once chosen, and provide a toggle fallback where unsupported.
const supportsPopover="popover" in HTMLElement.prototype;
const closeMore=()=>{
  const menu=document.getElementById("more-menu"),trigger=document.querySelector(".nav-more");
  if(!menu)return;
  if(supportsPopover)menu.hidePopover?.();
  else{menu.classList.remove("is-open");trigger?.setAttribute("aria-expanded","false")}
};
document.addEventListener("click",event=>{
  const menu=document.getElementById("more-menu");if(!menu)return;
  if(event.target.closest?.(".more-menu a")){closeMore();return}
  if(supportsPopover)return;
  const trigger=event.target.closest?.(".nav-more[popovertarget='more-menu']");
  if(trigger){event.preventDefault();const open=menu.classList.toggle("is-open");trigger.setAttribute("aria-expanded",String(open));if(open)menu.querySelector("a")?.focus();return}
  if(menu.classList.contains("is-open")&&!menu.contains(event.target))closeMore();
});
if(!supportsPopover)document.addEventListener("keydown",event=>{if(event.key==="Escape"&&document.getElementById("more-menu")?.classList.contains("is-open")){closeMore();document.querySelector(".nav-more")?.focus()}});
if(window.htmx){htmx.config.historyEnabled=false;htmx.config.scrollIntoViewOnBoost=false;htmx.config.defaultSettleDelay=0;htmx.config.historyCacheSize=0;htmx.config.refreshOnHistoryMiss=true;htmx.config.allowEval=false;htmx.config.includeIndicatorStyles=false}
const showAlert=text=>{const flash=document.getElementById("flash");if(!flash)return;const notice=document.createElement("div");notice.className="notice error";notice.setAttribute("role","alert");notice.textContent=text;flash.replaceChildren(notice)};
const connectionError=()=>showAlert("Connection lost. Check your connection and try again.");
document.addEventListener("htmx:sendError",connectionError);
document.addEventListener("htmx:timeout",connectionError);
document.addEventListener("htmx:responseError",()=>showAlert("Something went wrong. Please try again."));
// A title can appear in several home rails. Keep its favorite controls in sync and preserve keyboard focus.
document.addEventListener("htmx:afterSwap",event=>{
  const pendingFocus=event.detail.xhr&&pendingCardFocus.get(event.detail.xhr);
  if(pendingFocus){
    pendingCardFocus.delete(event.detail.xhr);
    const replacement=pendingFocus.card?.isConnected&&pendingFocus.card.querySelector(".card-action button");
    if(replacement&&document.activeElement===document.body)replacement.focus({preventScroll:true});
  }
  const card=event.detail.elt?.closest("[data-card-id]");
  const form=card?.querySelector('form[action^="/actions/favorite/"]');
  if(!form)return;
  const action=form.querySelector('[name="action"]').value;
  const copies=new Set([card.dataset.cardId]),membership=form.closest(".card-action")?.dataset.favoriteCopies;
  if(membership)try{for(const id of JSON.parse(membership))copies.add(id)}catch{}
  document.querySelectorAll("[data-card-id]").forEach(other=>{
    if(other===card||!copies.has(other.dataset.cardId))return;
    const otherForm=other.querySelector('form[action^="/actions/favorite/"]');
    if(!otherForm)return;
    otherForm.querySelector('[name="action"]').value=action;
    const button=otherForm.querySelector("button"),updated=form.querySelector("button");
    button.textContent=updated.textContent;
    const name=other.querySelector("h3")?.textContent;
    button.setAttribute("aria-label",name?(action==="remove"?"Remove "+name+" from favorites":"Add "+name+" to favorites"):updated.getAttribute("aria-label"));
  });
});
const register=()=>{const api=navigator.modelContext;if(!api?.registerTool)return;
api.registerTool({name:"search_openiptv",description:"Search the signed-in user's OpenIPTV catalog.",inputSchema:{type:"object",properties:{query:{type:"string","maxLength":128}},required:["query"]},execute:({query})=>{if(typeof query!=="string"||!query.trim())return{content:[{type:"text",text:"A search query is required."}],isError:true};location.assign(`/search?q=${encodeURIComponent(query.trim().slice(0,128))}`);return{content:[{type:"text",text:"Opened OpenIPTV search results."}]}}});
const sections=["home","live","movies","series","sports","guide","favorites","recordings","providers","settings","hidden-channels"];
api.registerTool({name:"open_openiptv_section",description:"Open an OpenIPTV section.",inputSchema:{type:"object",properties:{section:{type:"string",enum:sections}},required:["section"]},execute:({section})=>{if(!sections.includes(section))return{content:[{type:"text",text:"Unknown OpenIPTV section."}],isError:true};location.assign(section==="home"?"/":`/${section}`);return{content:[{type:"text",text:`Opened ${section}.`}]}}})};
if(document.readyState==="loading")document.addEventListener("DOMContentLoaded",register,{once:true});else register()
})();
