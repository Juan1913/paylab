package api

import (
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strings"
)

// static sirve el panel con fallback a index.html para rutas de la SPA.
func (s *Server) static(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		writeErr(w, 405, "method_not_allowed", "metodo no permitido")
		return
	}
	root := s.Cfg.PanelDir
	clean := path.Clean("/" + r.URL.Path)
	rel := filepath.FromSlash(strings.TrimPrefix(clean, "/"))
	if rel != "" {
		full := filepath.Join(root, rel)
		if fi, err := os.Lstat(full); err == nil && fi.Mode().IsRegular() {
			if strings.HasPrefix(clean, "/assets/") {
				w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
			} else {
				w.Header().Set("Cache-Control", "no-cache")
			}
			serveFile(w, r, full)
			return
		}
		if path.Ext(clean) != "" { // asset inexistente: no caer a index.html
			http.NotFound(w, r)
			return
		}
	}
	idx := filepath.Join(root, "index.html")
	if fi, err := os.Lstat(idx); err != nil || !fi.Mode().IsRegular() {
		http.Error(w, "panel no instalado (falta index.html en PANEL_DIR)", http.StatusNotFound)
		return
	}
	w.Header().Set("Cache-Control", "no-cache")
	serveFile(w, r, idx)
}

func serveFile(w http.ResponseWriter, r *http.Request, p string) {
	f, err := os.Open(p)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		http.NotFound(w, r)
		return
	}
	http.ServeContent(w, r, filepath.Base(p), fi.ModTime(), f)
}
