# Infraestructura en nube emulada (resumen)

Detalle y tablas de soporte del emulador: `infra/aws/README.md` y `infra/azure/README.md`. Fragmento de compose: `infra/localstack.compose.snippet.yml`.

## Como elegir nube y computo
- **Una nube a la vez** (memoria). El plano de control hace `tofu apply` en `infra/<provider>` con `use_emulator=true`.
- **AWS + `compute=ecs`**: camino mas ligero y con mejor cobertura en el emulador (ECS y ELBv2 desde plan Base). Recomendado para empezar.
- **AWS + `compute=eks`**: EKS, WAFv2 y CloudTrail en LocalStack requieren plan Ultimate; sin ese plan deja `enable_eks/enable_waf/enable_cloudtrail` en sus valores por defecto con emulador (ver README).
- **Azure + `compute=container_apps`**: ligero con `LS_AZURE_CONTAINER_APPS_RUNTIME=0` (solo plano de control). Azure en LocalStack es preview; Application Gateway y flow logs no existen en el emulador.
- **Azure + `compute=aks`**: el mas pesado (k3d dentro del emulador).
- Ambos emuladores requieren `LOCALSTACK_AUTH_TOKEN`; el plan Hobby es no comercial (https://docs.localstack.cloud/aws/licensing/).

## Estimacion de RAM (ESTIMACION, no medida)
| Perfil | RAM aprox. |
|---|---|
| Solo compose (nucleo, db, adquirente, simulador, edge) | ~1.3 GB (limites del compose: 640+384+64+96+64 MB) |
| + LocalStack AWS, plano de control only (`ecs` sin socket) | +~1 a 2 GB (limite del snippet: 2 GB) |
| AWS `ecs` con tareas reales (socket Docker) | +~2.5 GB de tareas Fargate (1024+256+512+512 MiB de memoria de tarea mas sobrecarga), total ~5 a 6 GB |
| AWS `eks` (Ultimate) | +~2 a 3 GB de k3d y nodos, total ~7 a 9 GB |
| Azure `container_apps` (runtime=0) | LocalStack Azure ~1 a 2 GB (limite del snippet: 3 GB) |
| Azure `aks` | ~3 GB o mas para k3d, total ~6 a 8 GB |
Recomendacion: con 8 GB usar `ecs` o `container_apps` con runtime=0 y detener el resto del stack mientras corre la nube; con 16 GB cualquiera de los perfiles de uno en uno.

## Controles implementados y requisito PCI DSS v4.0
Los numeros de requisito son de PCI DSS v4.0; **el mapeo control-requisito es inferencia mia** (no cita textual del estandar) y debe revisarse contra el documento oficial.
| Control | Requisito (inferencia) |
|---|---|
| CDE aislada: SG/NACL/NSG solo desde app por puertos concretos | 1.3.1, 1.3.2, 1.4.1 |
| Sin salida a internet desde CDE; salida de app solo HTTPS | 1.3.2, 1.2.5 |
| Valores por defecto endurecidos (SG por defecto vacia, sin puertos abiertos) | 2.2.1 |
| PAN cifrado: llave KMS / Key Vault de la boveda, solo el rol de `core` la usa | 3.5.1, 3.6.1 |
| Rotacion automatica de llaves (anual) | 3.7.4 |
| RDS/PostgreSQL/Storage/SQS/Secrets cifrados en reposo con llaves gestionadas | 3.5.1 |
| TLS 1.2+ en ALB/Application Gateway, solo-TLS en S3/SQS, TLS en base de datos | 4.2.1 |
| WAF con reglas gestionadas y rate limit en el borde | 6.4.2 |
| Roles IAM / identidades por servicio con minimo privilegio; secretos acotados por recurso | 7.2.1, 7.2.2, 7.2.5 |
| Secretos en Secrets Manager / Key Vault, no en imagen ni codigo | 8.6.2 |
| CloudTrail, Activity Log, flow logs, diagnostic settings, logs de contenedores | 10.2.1 |
| Logs en bucket/storage con versionado, bloqueo de acceso publico, validacion de CloudTrail | 10.3.2, 10.3.3 |
| Retencion de logs de 365 dias | 10.5.1 |
| Rol `auditor` / `Reader` de solo lectura para escaneres de configuracion | 11.3.1 (apoya el escaneo; inferencia), 1.2.7 (revision de reglas; inferencia) |

No cubierto por la infraestructura (esta en la aplicacion o fuera del lab): 3.3.1 (no guardar CVV), 6.2/6.3 (desarrollo seguro), 8.4 (MFA), 9 (fisico), 11.5 (deteccion de intrusiones/FIM), 12 (politicas).
