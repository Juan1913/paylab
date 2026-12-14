# PayLab: infraestructura Azure (OpenTofu/Terraform)

Equivalente a `infra/aws`. Provider `azurerm` (`~> 4.81`; `azapi` no se usa). Datos falsos. Etiqueta `paylab=true` en todo recurso
que admite tags (el provider azurerm no tiene `default_tags`; se pasa `local.tags` a cada recurso).

```bash
cd infra/azure
tofu init
tofu apply -var use_emulator=true -var compute=container_apps   # contra LocalStack for Azure (requiere token)
tofu apply -var compute=aks -var subscription_id=<tu-suscripcion> -var tenant_id=<tu-tenant>
```

Variables: `compute` (`container_apps`|`aks`), `region` (location, `eastus`), `project_name` (`paylab`), `use_emulator`,
`emulator_endpoint` (host:puerto para `metadata_host`; `localhost.localstack.cloud:4566`), `enable_app_gateway`, `enable_aks`,
`enable_flow_logs`, `enable_activity_log`, `enable_acr`, `enable_nat`, `enable_private_dns` (`null` = `!use_emulator`).

## Estructura
`modules/`: `network` (VNet, subredes public/app/aca/cde/cde-db, NSG, NAT), `keyvault` (RBAC, purge protection, llave con rotacion,
secretos, certificado autofirmado), `identity` (identidades administradas por servicio y `auditor`), `data` (PostgreSQL flexible
privado), `messaging` (Service Bus + dead-letter), `logging` (Log Analytics, Storage de logs, diagnostic settings, Activity Log),
`compute_aca`, `compute_aks`, `edge` (Application Gateway WAF_v2 + politica WAF). Roles en `rbac.tf`. Manifiestos K8s en `../k8s/`.

## Controles principales
- NSG por zona con denegar-todo explicito; CDE solo acepta de app por `cde_ports` y no tiene salida a internet (`default_outbound_access_enabled=false`).
- Key Vault: `rbac_authorization_enabled`, `purge_protection_enabled`, soft delete 90 d, red por defecto `Deny`, llave RSA-HSM con politica de rotacion.
- PostgreSQL flexible con acceso privado (subred delegada), `public_network_access_enabled=false`, TLS 1.2 minimo.
- Service Bus sin SAS (`local_auth_enabled=false`), TLS 1.2, cola `webhooks` con dead-lettering.
- Storage de logs: solo HTTPS, TLS 1.2, sin acceso publico ni claves compartidas, versionado, red `Deny`.
- Identidades administradas con roles acotados al secreto/llave/cola concretos. Auditor: `Reader` + `Security Reader` a nivel de
  suscripcion (identidad `auditor` y `auditor_principal_ids` propios); no leen secretos del plano de datos. Algunos checks de
  escaneres (p. ej. Prowler para Entra ID) necesitan ademas permisos de Microsoft Graph que este modulo no concede.
- Application Gateway WAF_v2 en modo Prevention (OWASP 3.2 + Bot Manager + regla de rate limit por IP), TLS 1.2+ (politica predefinida).
- VNet flow logs (los flow logs de NSG estan en retirada segun Microsoft) + Activity Log de la suscripcion a Log Analytics y Storage.

## Soporte en emulador (LocalStack for Azure)
Fuentes (consultadas el 2026-12-14): https://docs.localstack.cloud/azure/ , /azure/getting-started/ , /azure/services/ y la pagina de cada servicio.
La doc indica que se requiere `LOCALSTACK_AUTH_TOKEN`, imagen `localstack/localstack-azure`, puerto 4566. El producto esta en preview.
Guia de Terraform (via resultado de busqueda de https://azure.localstack.cloud/user-guides/sdks/terraform , que redirige a la doc nueva y no pude abrir):
`azurerm` fijado en 4.14.0, `features {}`, `subscription_id` de relleno y `metadata_host="localhost.localstack.cloud:4566"`.
**Desviacion:** aqui se fija `~> 4.81` (atributos como `resource_versionless_id` no existen en 4.14); compatibilidad con el emulador NO VERIFICADA.
Autenticacion (client id/secret/tenant) contra el emulador y TLS de `metadata_host` desde la red de compose: NO VERIFICADO.
`resource_provider_registrations = "none"` con emulador es una eleccion mia, no de la doc de LocalStack.

| Recurso (modulo) | Soportado en emulador | Nota |
|---|---|---|
| Resource group, VNet, subredes, NSG (`network`) | Si, parcial | https://docs.localstack.cloud/azure/services/virtual-network/ . 19/29 ops. "El emulador no enruta trafico ni aplica reglas de seguridad". Sin persistencia al reiniciar |
| NAT Gateway, delegaciones de subred, service endpoints | NO VERIFICADO | `enable_nat = !use_emulator` |
| Application Gateway (`edge`) | NO | La misma pagina: Application Gateway (clasico) y Network Watcher con flow logs "no implementados"; solo se lista App Gateway for Containers. `enable_app_gateway`/`enable_flow_logs = !use_emulator` |
| Key Vault (`keyvault`) | Si, parcial | https://docs.localstack.cloud/azure/services/key-vault/ . 89/155 ops. RBAC apagado por defecto (`LS_AZURE_ENFORCE_RBAC`). Llaves `*-HSM` rechazadas (por eso `RSA` con emulador). Rotacion sin scheduler. Certificados: emisor `Self` valido. Purge protection / network_acls: NO VERIFICADO |
| PostgreSQL flexible server (`data`) | NO VERIFICADO | La lista de proveedores (https://docs.localstack.cloud/azure/services/) incluye `DBforPostgreSQL` (flexible servers) pero no pude abrir su pagina. Acceso privado y zona DNS privada: NO VERIFICADO (`enable_private_dns = !use_emulator`) |
| Service Bus + dead-letter (`messaging`) | Si, parcial | https://docs.localstack.cloud/azure/services/service-bus/ . 52/83 ops. Reglas de red guardadas pero no aplicadas; el dead-letter se reporta por contadores, comportamiento detallado NO VERIFICADO |
| Storage Account (`logging`) | Si, parcial | https://docs.localstack.cloud/azure/services/storage-accounts/ . 51/81 ops. Management policy, infraestructura de cifrado doble y `shared_access_key_enabled=false`: NO VERIFICADO |
| Log Analytics workspace (`logging`) | Si (listado) | `OperationalInsights` en https://docs.localstack.cloud/azure/services/ . Detalle NO VERIFICADO |
| Diagnostic settings / Activity Log | NO VERIFICADO | `Insights` lista "diagnostics" pero sin detalle; el de suscripcion se desactiva con emulador (`enable_activity_log`) |
| Role assignments, identidades administradas (`rbac.tf`, `identity`) | Si (listados) | `Authorization` y `ManagedIdentity` en la lista de proveedores; pagina de roles menciona enforcement opcional. Roles integrados usados (Reader, Security Reader, Key Vault *, Service Bus Data *): NO VERIFICADO |
| Container Apps (`compute_aca`) | Si, parcial | https://docs.localstack.cloud/azure/services/container-apps/ . 96/173 ops; sin autoscaling; `LS_AZURE_CONTAINER_APPS_RUNTIME=0` = solo plano de control. VNet connections no implementadas (la integracion con subred puede no reflejarse) |
| AKS (`compute_aks`) | Si, parcial | https://docs.localstack.cloud/azure/services/aks/ . Respaldado por k3d; 83/156 ops; politicas de red siempre aplicadas; clusters privados, Entra ID/RBAC y rangos IP autorizados NO se aplican |
| Azure Container Registry (`enable_acr`) | NO VERIFICADO | |

## Pruebas offline
`tofu test` ejecuta `plan` con `mock_provider` para ambos `compute` y valida que un valor invalido falla.

## Supuestos
- "2 AZ": se logra con `zones = ["1","2"]` en AKS/Application Gateway/IP, no con subredes por zona (en Azure las subredes abarcan zonas).
- Application Gateway usa IP publica (requisito del SKU v2 sin la funcion de red aislada); el NSG de la subred limita el origen (`app_gateway_ingress_cidrs`).
- Container Apps: no expone `readOnlyRootFilesystem` ni `runAsUser` en `azurerm`; se delega en que la imagen use un usuario no root. Llamadas internas entre apps usan HTTP dentro del entorno.
- AKS: el pool `cde` en subredes sin salida requiere salida controlada (firewall/UDR o ACR privado) para arrancar nodos; no se crea.
- Key Vault con red `Deny`: para que OpenTofu cree secretos desde tu maquina agrega tu IP en `admin_ip_cidrs`.
- Service Bus `Standard`: Premium (reglas de red/endpoints privados) es mas caro; se cambia con `servicebus_sku`.
