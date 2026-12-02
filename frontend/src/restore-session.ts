// A restored page can predate a logout or account change in the other entry.
window.addEventListener("pageshow", event => {
  if (event.persisted) window.location.reload();
});
