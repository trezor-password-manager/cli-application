# manifest.json for Firefox (what's signed and installed): an event page, not Chrome's service
# worker; no side panel (Firefox has its sidebar); updates from the web page ($update).
del(.side_panel)
| .permissions -= ["sidePanel"]
| .background = {scripts: ["background.js"], type: "module"}
| .browser_specific_settings.gecko.update_url = $update
