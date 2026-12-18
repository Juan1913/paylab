# security-lab

Herramientas de práctica de seguridad que se ejecutan **al lado** de PayLab y
nunca dentro: PayLab es el objetivo, esto es el equipo de defensa/auditoría.
Sin cambios en el núcleo ni en el panel. Todo es local (127.0.0.1) y con datos falsos.

| Herramienta | Para qué | Comando |
|---|---|---|
| **Trivy** | CVE en imágenes, misconfiguraciones (compose, Dockerfiles, nginx), dependencias y secretos en el código | `security-lab/scripts/trivy.sh [images\|config\|fs\|all]` |
| **Lynis** | Auditoría de endurecimiento del equipo anfitrión (solo lectura) | `security-lab/scripts/lynis.sh [--root]` |
| **Wazuh** | SIEM/EDR de un nodo; lee `logs/core.json` y `logs/edge-access.json` | `security-lab/scripts/wazuh.sh [up\|down\|status\|clean]` |

Informes en `security-lab/reports/` y cachés en `security-lab/.cache/` (ambos fuera de git).
`security-lab/scripts/summary.py` resume los informes de imágenes de Trivy.

## Notas
- **Trivy** corre en contenedor, sin socket de Docker (las imágenes se pasan con `docker save`).
  `SEVERITY=CRITICAL` para filtrar más. El análisis de Maven usa `--offline-scan` para no
  agotar el límite de peticiones de Maven Central.
- **Lynis** sin root omite pruebas; con `--root` pide `sudo`. Sus recomendaciones son del
  anfitrión, no de PayLab.
- **Wazuh** pide ~4-8 GB de RAM y `vm.max_map_count >= 262144`
  (`sudo sysctl -w vm.max_map_count=262144`). Se fija a la versión `WZ_VERSION` (v4.14.11),
  publica todos los puertos solo en loopback (`wazuh.override.yml`) y monta `logs/` en solo
  lectura. Las credenciales por defecto de Wazuh están en su `.env`: cámbialas si vas a
  dejarlo levantado.
- Nessus/OpenVAS: escanean solo `127.0.0.1` (edge `:8080`, panel `:8090`). Nessus Essentials
  es de uso no comercial y su límite de IP se confirma al registrarse; OpenVAS/Greenbone es
  la alternativa libre.

## Estado de dependencias (Trivy)
Imágenes Go (control, acquirer, merchantsim, issuer): 0 HIGH/CRITICAL con arreglo.
Núcleo: quedan avisos que exigen saltar de versión mayor (Spring 7, Tomcat 11) o parches del
sistema base Debian aún no publicados; se revisan al actualizar Spring Boot.
