(function () {
  "use strict";
  const buttons = Array.from(document.querySelectorAll("button"));
  const result = document.getElementById("result");
  function send(operation, key, value) {
    try {
      const data = [new tizen.ApplicationControlData(key, [value])];
      const request = new tizen.ApplicationControl(operation, null, null, null, data);
      tizen.application.launchAppControl(request, "OpenTVDev1.Web", () => { result.textContent = "Sent"; },
        error => { result.textContent = "Send failed · " + error.name; });
    } catch (error) { result.textContent = "Send failed · " + error.name; }
  }
  function tile(data) {
    send("http://samsung.com/appcontrol/operation/eden_resume", "PAYLOAD", JSON.stringify({values:JSON.stringify(data)}));
  }
  buttons[0].onclick = () => send("http://tizen.org/appcontrol/operation/search", "http://tizen.org/appcontrol/data/text", "fixture news");
  buttons[1].onclick = () => tile({v:1, action:"openContinue"});
  buttons[2].onclick = () => tile({v:1, action:"details", kind:"movie", id:"1:movie:batch8-missing-fixture"});
  buttons[3].onclick = () => tile({v:1, action:"resume", kind:"episode"});
  document.addEventListener("keydown", event => {
    const i = buttons.indexOf(document.activeElement);
    if (!["ArrowUp","ArrowDown"].includes(event.key)) return;
    event.preventDefault();
    buttons[Math.max(0, Math.min(buttons.length - 1, i + (event.key === "ArrowUp" ? -1 : 1)))].focus();
  });
  buttons[0].focus();
})();
