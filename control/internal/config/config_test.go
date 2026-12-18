package config

import (
	"strings"
	"testing"
	"time"
)

// Entorno minimo valido para Load.
func baseEnv(extra map[string]string) func(string) string {
	env := map[string]string{
		"LAB_CONTROL_TOKEN": strings.Repeat("a", MinTokenLen),
		"LAB_ADMIN_TOKEN":   strings.Repeat("b", MinTokenLen),
	}
	for k, v := range extra {
		env[k] = v
	}
	return func(k string) string { return env[k] }
}

// Regresion: sin ScenarioTO el timeout del escenario es 0 y cada ejecucion
// falla al instante con "no se pudo contactar con merchantsim".
func TestLoadDefaultsScenarioTimeout(t *testing.T) {
	c, err := Load(baseEnv(nil))
	if err != nil {
		t.Fatal(err)
	}
	if c.ScenarioTO != 75*time.Minute {
		t.Fatalf("ScenarioTO = %v, quiero 75m", c.ScenarioTO)
	}
}

func TestLoadScenarioTimeoutFromEnv(t *testing.T) {
	c, err := Load(baseEnv(map[string]string{"SCENARIO_TIMEOUT": "10m"}))
	if err != nil {
		t.Fatal(err)
	}
	if c.ScenarioTO != 10*time.Minute {
		t.Fatalf("ScenarioTO = %v, quiero 10m", c.ScenarioTO)
	}
}

// Los servicios que el panel muestra como gestionables deben estar permitidos por defecto
// (issuer faltaba y reiniciarlo devolvia 404); los protegidos nunca lo estan.
func TestLoadDefaultAllowedServices(t *testing.T) {
	c, err := Load(baseEnv(nil))
	if err != nil {
		t.Fatal(err)
	}
	for _, n := range []string{"core", "acquirer", "issuer", "merchantsim", "edge", "waf"} {
		if !c.Allowed[n] {
			t.Errorf("%s deberia estar permitido", n)
		}
	}
	for n := range Protected {
		if c.Allowed[n] {
			t.Errorf("%s esta protegido y no puede estar permitido", n)
		}
	}
}
