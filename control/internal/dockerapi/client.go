// Package dockerapi es un cliente minimo de la API HTTP de Docker Engine,
// pensado para hablar con un proxy de socket (tecnativa/docker-socket-proxy).
package dockerapi

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// ErrNotFound indica que el contenedor o servicio no existe.
var ErrNotFound = errors.New("contenedor no encontrado")

// Container es un contenedor del proyecto compose.
type Container struct {
	ID      string
	Service string
	State   string // running|exited|restarting|...
	Status  string
}

// Detail es el resultado resumido de inspeccionar un contenedor.
type Detail struct {
	Running    bool
	Restarting bool
	Health     string // healthy|unhealthy|starting|"" (sin healthcheck)
	StartedAt  time.Time
	Tty        bool
	ExitCode   int
}

// API es la superficie que usan el resto de paquetes (y los tests).
type API interface {
	ListProject(ctx context.Context, project string) ([]Container, error)
	Inspect(ctx context.Context, id string) (Detail, error)
	Action(ctx context.Context, id, action string) error
	Logs(ctx context.Context, id string, tail int) ([]string, error)
	MemMB(ctx context.Context, id string) (float64, error)
}

// Client implementa API contra un endpoint HTTP.
type Client struct {
	base string
	hc   *http.Client
}

// New crea un cliente a partir de DOCKER_HOST (tcp://host:port o http://host:port).
func New(host string) (*Client, error) {
	u := strings.Replace(host, "tcp://", "http://", 1)
	pu, err := url.Parse(u)
	if err != nil || pu.Scheme != "http" || pu.Host == "" {
		return nil, fmt.Errorf("DOCKER_HOST invalido: %q", host)
	}
	return &Client{base: strings.TrimRight(u, "/"), hc: &http.Client{Timeout: 70 * time.Second}}, nil
}

func (c *Client) do(ctx context.Context, method, path string, q url.Values, limit int64) (int, []byte, error) {
	u := c.base + path
	if len(q) > 0 {
		u += "?" + q.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, method, u, nil)
	if err != nil {
		return 0, nil, err
	}
	resp, err := c.hc.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, limit))
	return resp.StatusCode, b, err
}

// ListProject lista los contenedores (todos los estados) del proyecto compose.
func (c *Client) ListProject(ctx context.Context, project string) ([]Container, error) {
	filters, _ := json.Marshal(map[string][]string{"label": {"com.docker.compose.project=" + project}})
	code, b, err := c.do(ctx, "GET", "/containers/json", url.Values{"all": {"1"}, "filters": {string(filters)}}, 8<<20)
	if err != nil {
		return nil, err
	}
	if code != 200 {
		return nil, fmt.Errorf("docker: listar contenedores: http %d", code)
	}
	var raw []struct {
		ID     string            `json:"Id"`
		State  string            `json:"State"`
		Status string            `json:"Status"`
		Labels map[string]string `json:"Labels"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return nil, err
	}
	out := make([]Container, 0, len(raw))
	for _, r := range raw {
		svc := r.Labels["com.docker.compose.service"]
		if svc == "" {
			continue
		}
		out = append(out, Container{ID: r.ID, Service: svc, State: r.State, Status: r.Status})
	}
	return out, nil
}

// Inspect devuelve estado y salud de un contenedor.
func (c *Client) Inspect(ctx context.Context, id string) (Detail, error) {
	code, b, err := c.do(ctx, "GET", "/containers/"+url.PathEscape(id)+"/json", nil, 4<<20)
	if err != nil {
		return Detail{}, err
	}
	if code == 404 {
		return Detail{}, ErrNotFound
	}
	if code != 200 {
		return Detail{}, fmt.Errorf("docker: inspect: http %d", code)
	}
	var raw struct {
		State struct {
			Running    bool
			Restarting bool
			StartedAt  string
			ExitCode   int
			Health     *struct{ Status string }
		}
		Config struct{ Tty bool }
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return Detail{}, err
	}
	d := Detail{Running: raw.State.Running, Restarting: raw.State.Restarting, Tty: raw.Config.Tty, ExitCode: raw.State.ExitCode}
	if raw.State.Health != nil {
		d.Health = raw.State.Health.Status
	}
	if t, err := time.Parse(time.RFC3339Nano, raw.State.StartedAt); err == nil && t.Year() > 1 {
		d.StartedAt = t
	}
	return d, nil
}

// Action ejecuta start|stop|restart. 304 (ya en ese estado) se considera exito.
func (c *Client) Action(ctx context.Context, id, action string) error {
	switch action {
	case "start", "stop", "restart":
	default:
		return fmt.Errorf("accion no soportada: %q", action)
	}
	q := url.Values{}
	if action != "start" {
		q.Set("t", "10")
	}
	code, _, err := c.do(ctx, "POST", "/containers/"+url.PathEscape(id)+"/"+action, q, 1<<20)
	if err != nil {
		return err
	}
	switch code {
	case 204, 304:
		return nil
	case 404:
		return ErrNotFound
	default:
		return fmt.Errorf("docker: %s: http %d", action, code)
	}
}

// Logs devuelve las ultimas tail lineas (stdout+stderr) ya demultiplexadas.
func (c *Client) Logs(ctx context.Context, id string, tail int) ([]string, error) {
	d, err := c.Inspect(ctx, id)
	if err != nil {
		return nil, err
	}
	q := url.Values{"stdout": {"1"}, "stderr": {"1"}, "tail": {strconv.Itoa(tail)}}
	code, b, err := c.do(ctx, "GET", "/containers/"+url.PathEscape(id)+"/logs", q, 4<<20)
	if err != nil {
		return nil, err
	}
	if code == 404 {
		return nil, ErrNotFound
	}
	if code != 200 {
		return nil, fmt.Errorf("docker: logs: http %d", code)
	}
	if !d.Tty {
		b = demux(b)
	}
	s := strings.TrimRight(string(b), "\r\n")
	if s == "" {
		return []string{}, nil
	}
	lines := strings.Split(s, "\n")
	for i, l := range lines {
		lines[i] = strings.TrimRight(l, "\r")
	}
	if len(lines) > tail {
		lines = lines[len(lines)-tail:]
	}
	return lines, nil
}

// demux quita las cabeceras de 8 bytes del flujo multiplexado de Docker.
func demux(b []byte) []byte {
	var out bytes.Buffer
	for len(b) >= 8 {
		if b[0] > 2 || b[1] != 0 || b[2] != 0 || b[3] != 0 {
			out.Write(b) // no multiplexado: devolver tal cual
			return out.Bytes()
		}
		n := int(binary.BigEndian.Uint32(b[4:8]))
		b = b[8:]
		if n > len(b) {
			n = len(b)
		}
		out.Write(b[:n])
		b = b[n:]
	}
	return out.Bytes()
}

// MemMB devuelve la memoria usada (sin cache de ficheros) en MiB.
func (c *Client) MemMB(ctx context.Context, id string) (float64, error) {
	code, b, err := c.do(ctx, "GET", "/containers/"+url.PathEscape(id)+"/stats", url.Values{"stream": {"false"}, "one-shot": {"true"}}, 4<<20)
	if err != nil {
		return 0, err
	}
	if code != 200 {
		return 0, fmt.Errorf("docker: stats: http %d", code)
	}
	var raw struct {
		MemoryStats struct {
			Usage uint64
			Stats map[string]uint64
		} `json:"memory_stats"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return 0, err
	}
	u := raw.MemoryStats.Usage
	cache := raw.MemoryStats.Stats["inactive_file"]
	if cache == 0 {
		cache = raw.MemoryStats.Stats["total_inactive_file"]
	}
	if cache < u {
		u -= cache
	}
	return float64(u) / (1 << 20), nil
}
