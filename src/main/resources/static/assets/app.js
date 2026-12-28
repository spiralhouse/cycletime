// Everything here is an extra: without scripts, pages work through links and forms.
(() => {
  "use strict";
  const BUSY = "#live details[open]:focus-within, #live .dragging";
  const alertBox = () => document.getElementById("connection");

  const problem = (text) => {
    const box = alertBox();
    if (!box) return;
    box.textContent = text;
    box.hidden = !text;
  };

  // The live part is fetched every few seconds, but never while hidden or being worked with.
  document.addEventListener("htmx:beforeRequest", (event) => {
    if (event.target.id !== "live" || event.detail.requestConfig.verb !== "get") return;
    if (document.hidden || document.querySelector(BUSY)) event.preventDefault();
  });
  document.addEventListener("htmx:afterRequest", (event) => {
    const status = event.detail.xhr.status;
    if ((status >= 200 && status < 300) || status === 409) problem("");
  });
  document.addEventListener("htmx:responseError", (event) => {
    problem(event.detail.xhr.status === 401
      ? "You are signed out. Reload this page to sign in again."
      : "The last update failed. What you see may be out of date; reload the page.");
  });
  document.addEventListener("htmx:sendError", () =>
    problem("CycleTime is not answering. What you see may be out of date."));

  // The pressed button goes away with the part it was in; carry on from the same task, or from
  // the question a refusal asks. Both may be far from where the button was.
  let moved = null;
  document.addEventListener("htmx:beforeRequest", (event) => {
    if (event.detail.requestConfig.verb === "post") moved = event.target.elements?.issue?.value;
  });
  document.addEventListener("htmx:afterSettle", () => {
    if (!moved) return;
    const question = document.querySelector("#notice .takeover [name=reason]");
    if (question) {
      question.focus();
    } else if (document.activeElement === document.body) {
      const from = document.querySelector(`.card [name=issue][value="${moved}"]`);
      (from ? from.closest("details").querySelector("summary") : document.querySelector("#live .moves button"))?.focus();
    }
    document.querySelector("#notice [role=alert]")?.scrollIntoView({ block: "nearest" });
    moved = null;
  });

  // Dragging a card is the same as pressing its "Move to" button for that column.
  let card = null;
  const columnOf = (event) => (card ? event.target.closest(".column") : null);
  const clearOver = () => document.querySelectorAll(".over").forEach((c) => c.classList.remove("over"));

  document.addEventListener("dragstart", (event) => {
    card = event.target.closest?.(".card");
    if (!card) return;
    event.dataTransfer.effectAllowed = "move";
    event.dataTransfer.setData("text/plain", card.dataset.key);
    card.classList.add("dragging");
  });
  document.addEventListener("dragover", (event) => {
    const column = columnOf(event);
    clearOver();
    if (!column) return;
    event.preventDefault();
    column.classList.add("over");
  });
  document.addEventListener("drop", (event) => {
    const column = columnOf(event);
    if (!column) return;
    event.preventDefault();
    const button = card.querySelector(`button[value="${column.dataset.status}"]`);
    if (button) button.click();
  });
  document.addEventListener("dragend", () => {
    clearOver();
    card?.classList.remove("dragging");
    card = null;
  });
})();
