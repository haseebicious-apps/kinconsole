package web

import (
	"io/fs"
	"net/http"
	"strings"

	webassets "github.com/haseebicious/kinconsole/server/web"
)

// Handler serves the embedded vanilla HTML/CSS/ESM-JS PC Second-Screen Dashboard.
func Handler() http.Handler {
	sub, err := fs.Sub(webassets.FS, ".")
	if err != nil {
		panic(err)
	}
	fileServer := http.FileServer(http.FS(sub))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/api/") || r.URL.Path == "/ws" {
			http.NotFound(w, r)
			return
		}
		if r.URL.Path == "/" || r.URL.Path == "/index.html" {
			w.Header().Set("Cache-Control", "no-store")
		} else {
			w.Header().Set("Cache-Control", "public, max-age=300")
		}
		fileServer.ServeHTTP(w, r)
	})
}
