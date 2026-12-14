package wompi

import (
	"encoding/json"
	"net/http"
)

func jsonNumber(s string) any { return json.Number(s) }

func decode(r *http.Request, v any) error { return json.NewDecoder(r.Body).Decode(v) }
