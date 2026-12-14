// Package config carga y valida la configuracion desde el entorno.
package config

import (
	"errors"
	"fmt"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// MinTokenLen es la longitud minima aceptada para LAB_CONTROL_TOKEN.
const MinTokenLen = 24

// Protected son servicios sobre los que la API nunca actua (403), aunque
// aparezcan en ALLOWED_SERVICES.
var Protected = map[string]bool{"control": true, "dockerproxy": true, "db": true}

// Config agrupa los ajustes del servicio.
type Config struct {
	Addr          string
	ControlToken  string
	AdminToken    string
	CoreAdminURL  string
	MerchantSim   string
	DockerHost    string
	Project       string
	ScenariosDir  string
	InfraDir      string
	DataDir       string
	PanelDir      string
	Allowed       map[string]bool
	RatePerSec    float64
	RateBurst     float64
	AuthFailPerMn float64
	EdgeURL       string
	ControlURL    string
	LogFiles      []string
	Events        []string
	PluginDir     string
	HealthTimeout time.Duration
	JobTimeout    time.Duration
	ScenarioTO    time.Duration
	Merchants     []Merchant
}

// Merchant son las credenciales de laboratorio de un comercio virtual.
type Merchant struct {
	Name, Profile, Key string
}

func env(get func(string) string, k, def string) string {
	if v := strings.TrimSpace(get(k)); v != "" {
		return v
	}
	return def
}

func envF(get func(string) string, k string, def float64) float64 {
	if v := get(k); v != "" {
		if f, err := strconv.ParseFloat(v, 64); err == nil && f > 0 {
			return f
		}
	}
	return def
}

func envD(get func(string) string, k string, def time.Duration) time.Duration {
	if v := get(k); v != "" {
		if d, err := time.ParseDuration(v); err == nil && d > 0 {
			return d
		}
	}
	return def
}

func split(s string) []string {
	var out []string
	for _, p := range strings.Split(s, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

// Load lee la configuracion; devuelve error si es insegura o incompleta.
func Load(get func(string) string) (*Config, error) {
	if get == nil {
		get = os.Getenv
	}
	c := &Config{
		Addr:          env(get, "CONTROL_ADDR", ":9300"),
		ControlToken:  get("LAB_CONTROL_TOKEN"),
		AdminToken:    get("LAB_ADMIN_TOKEN"),
		CoreAdminURL:  strings.TrimRight(env(get, "CORE_ADMIN_URL", "http://core:8080"), "/"),
		MerchantSim:   strings.TrimRight(env(get, "MERCHANTSIM_URL", "http://merchantsim:9200"), "/"),
		DockerHost:    env(get, "DOCKER_HOST", "tcp://dockerproxy:2375"),
		Project:       env(get, "COMPOSE_PROJECT", "paylab"),
		ScenariosDir:  env(get, "SCENARIOS_DIR", "/scenarios"),
		InfraDir:      env(get, "INFRA_DIR", "/infra"),
		DataDir:       env(get, "DATA_DIR", "/data"),
		PanelDir:      env(get, "PANEL_DIR", "/panel"),
		RatePerSec:    envF(get, "RATE_PER_SEC", 20),
		RateBurst:     envF(get, "RATE_BURST", 60),
		AuthFailPerMn: envF(get, "AUTH_FAIL_PER_MIN", 10),
		EdgeURL:       env(get, "EDGE_URL", "http://localhost:8080"),
		ControlURL:    env(get, "CONTROL_URL", "http://localhost:8090"),
		LogFiles:      split(env(get, "ACCESS_LOG_FILES", "./logs/core.json,./logs/edge-access.json")),
		Events: split(env(get, "ACCESS_EVENTS",
			"auth_failed,rate_limited,fraud_rule_hit,session_created,payment_approved,payment_declined,webhook_delivered,webhook_failed")),
		PluginDir:     get("TOFU_PLUGIN_DIR"),
		HealthTimeout: envD(get, "CLOUD_HEALTH_TIMEOUT", 180*time.Second),
		JobTimeout:    envD(get, "CLOUD_JOB_TIMEOUT", 30*time.Minute),
		ScenarioTO:    envD(get, "SCENARIO_TIMEOUT", 75*time.Minute),
	}
	if c.ControlToken == "" {
		return nil, errors.New("LAB_CONTROL_TOKEN vacio: genera uno con `openssl rand -hex 32`")
	}
	if len(c.ControlToken) < MinTokenLen {
		return nil, fmt.Errorf("LAB_CONTROL_TOKEN demasiado corto (minimo %d caracteres)", MinTokenLen)
	}
	if c.AdminToken == "" {
		return nil, errors.New("LAB_ADMIN_TOKEN vacio: es necesario para los proxies /api/payments|webhooks|fraud|stats")
	}
	if c.AdminToken == c.ControlToken {
		return nil, errors.New("LAB_ADMIN_TOKEN y LAB_CONTROL_TOKEN deben ser distintos")
	}
	for _, u := range []string{c.CoreAdminURL, c.MerchantSim} {
		pu, err := url.Parse(u)
		if err != nil || (pu.Scheme != "http" && pu.Scheme != "https") || pu.Host == "" {
			return nil, fmt.Errorf("URL invalida: %q", u)
		}
	}
	if !strings.HasPrefix(c.DockerHost, "tcp://") && !strings.HasPrefix(c.DockerHost, "http://") {
		return nil, errors.New("DOCKER_HOST debe ser tcp://host:puerto (proxy de socket); no se admite unix:// ni docker.sock")
	}
	allowed := "core,acquirer,merchantsim,edge,localstack-aws,localstack-azure"
	c.Allowed = map[string]bool{}
	for _, s := range split(env(get, "ALLOWED_SERVICES", allowed)) {
		if !Protected[s] {
			c.Allowed[s] = true
		}
	}
	for i := 1; i <= 50; i++ {
		n := strconv.Itoa(i)
		name, key := get("MERCHANT_"+n+"_NAME"), get("MERCHANT_"+n+"_KEY")
		if name == "" && key == "" {
			continue
		}
		c.Merchants = append(c.Merchants, Merchant{Name: name, Key: key, Profile: env(get, "MERCHANT_"+n+"_PROFILE", "generic")})
	}
	return c, nil
}

// SecretValues devuelve valores que nunca deben aparecer en logs/respuestas de logs.
func (c *Config) SecretValues(get func(string) string) []string {
	out := []string{c.ControlToken, c.AdminToken}
	for _, m := range c.Merchants {
		out = append(out, m.Key)
	}
	for _, k := range []string{"VAULT_KEY", "CHECKOUT_SECRET", "POSTGRES_PASSWORD", "LOCALSTACK_AUTH_TOKEN"} {
		if v := get(k); v != "" {
			out = append(out, v)
		}
	}
	for i := 1; i <= 50; i++ {
		if v := get("MERCHANT_" + strconv.Itoa(i) + "_WHSEC"); v != "" {
			out = append(out, v)
		}
	}
	return out
}
