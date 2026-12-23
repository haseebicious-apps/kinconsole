package webassets

import "embed"

//go:embed index.html styles.css app.js webrtc.js
var FS embed.FS
