# manifest.json for Chrome, Edge, Brave (what goes to their stores): a service worker; no
# Firefox-only keys.
del(.sidebar_action, .browser_specific_settings)
| .background = {service_worker: "background.js", type: "module"}
