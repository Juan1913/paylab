# PayLab: infraestructura AWS (OpenTofu/Terraform)

Laboratorio defensivo con datos falsos. Mismo codigo contra LocalStack (`use_emulator=true`) o una cuenta propia de pruebas.
Todo recurso etiquetable lleva `paylab=true` (provider `default_tags`) para poder destruir el entorno.

```bash
cd infra/aws
tofu init
tofu apply -var use_emulator=true -var compute=ecs          # contra LocalStack (requiere token, ver abajo)
tofu apply -var compute=eks -var region=us-east-1            # cuenta real propia: responsabilidad del usuario
tofu destroy ...
```

Variables clave: `compute` (`ecs`|`eks`), `region`, `project_name` (=`paylab`), `use_emulator`, `emulator_endpoint`
(=`http://localstack-aws:4566`), `enable_waf`, `enable_eks`, `enable_cloudtrail`, `enable_vpc_endpoints`,
`enable_service_discovery`, `enable_alb`, `alb_internal`. Las `enable_*` con valor `null` se resuelven segun `use_emulator`
(se desactivan lo que el emulador no soporta en los planes base; ver tabla).

## Estructura
`modules/`: `network` (VPC, 2 AZ, subredes public/app/cde, SG, NACL, endpoints, flow logs), `kms` (llave de boveda y de datos),
`iam` (roles por servicio + `auditor`), `messaging` (SQS+DLQ), `log_bucket`/`logging` (S3 + CloudTrail), `data` (RDS), `secrets`,
`edge` (ACM autofirmado, ALB HTTPS, WAFv2), `compute_ecs`, `compute_eks`. Manifiestos de Kubernetes (namespaces por zona,
NetworkPolicies, cargas restringidas) en `../k8s/`.

## Controles principales
- CDE sin ruta a internet; solo acepta de la zona app por `cde_ports` (SG + NACL); sin 0.0.0.0/0 de entrada.
- KMS boveda: rotacion anual, politica con denegacion de uso criptografico a todo principal salvo el rol de `core`.
- RDS PostgreSQL 16 cifrado con KMS, no publico, subredes CDE, `rds.force_ssl=1`.
- S3 de logs: SSE-KMS, bloqueo de acceso publico, versionado, politica solo TLS (1.2+), CloudTrail con validacion de logs.
- ECS: usuario `10001:10001`, rootfs de solo lectura, `drop ALL` capabilities, logs a CloudWatch (KMS, retencion 365 d).
- Rol `auditor` de SOLO LECTURA: `SecurityAudit` + `ViewOnlyAccess` + deny explicito de secretos/descifrado/escritura.
  Asumir con `sts:AssumeRole` y `ExternalId` (`auditor_external_id`); apunta Prowler a ese rol.

## Soporte en emulador (LocalStack for AWS)
Fuente: documentacion oficial por servicio, consultada el 2026-12-14 (`https://docs.localstack.cloud/aws/services/<servicio>/`;
licencias: https://docs.localstack.cloud/aws/licensing/). "Plan" = "disponible desde el plan X" segun la propia doc
(Hobby = no comercial; Base/Ultimate = comerciales). Los conteos son "operaciones implementadas de las rastreadas".
La doc afirma que se requiere `LOCALSTACK_AUTH_TOKEN` para activar LocalStack for AWS.

| Recurso (modulo) | Soportado en emulador | Nota |
|---|---|---|
| VPC, subredes, rutas, IGW, NAT, SG, NACL, flow logs (`network`) | Si, como CRUD/mock | https://docs.localstack.cloud/aws/services/ec2/ . Todos los planes (mock). NACL y flow logs: crear/borrar/describir. No hay enforcement de trafico documentado. La doc indica que solo se soporta el SG `default` en el contexto de instancias Docker; SG personalizados: NO VERIFICADO |
| VPC endpoints interfaz (`network`) | NO VERIFICADO | Crear/describir listado como implementado; comportamiento (DNS privado) no documentado. Por eso `enable_vpc_endpoints = !use_emulator` |
| KMS (`kms`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/kms/ . `EnableKeyRotation`/`RotateKeyOnDemand` implementados, `ListKeyRotations` no. `rotation_period_in_days` y enforcement de la politica de llave: NO VERIFICADO |
| Secrets Manager (`secrets`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/secretsmanager/ . 22/23 operaciones. Rotacion requiere Lambda (no se configura) |
| RDS PostgreSQL (`data`) | Si (Base) | https://docs.localstack.cloud/aws/services/rds/ . PG 13-17. `storage_encrypted` solo se refleja, no cifra; `rds.force_ssl` aceptado pero no se aplica; IAM auth no se valida. Parameter groups: NO VERIFICADO. 91/168 ops |
| SQS + DLQ (`messaging`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/sqs/ . DLQ y redrive soportados. SSE-KMS: la pagina no lo menciona, NO VERIFICADO |
| S3 logs (`log_bucket`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/s3/ . Policy, public access block, versionado y cifrado por defecto implementados. Evaluacion de la politica, lifecycle y ownership controls: NO VERIFICADO |
| CloudTrail (`logging`) | Si, solo plan Ultimate | https://docs.localstack.cloud/aws/services/cloudtrail/ . 17/60 ops (Create/Update/Start/Stop trail, selectors). Validacion de logs y multi-region: NO VERIFICADO. Por eso `enable_cloudtrail = !use_emulator` |
| IAM (`iam`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/iam/ . 151/180 ops; enforcement de politicas opcional. Existencia de las politicas gestionadas `SecurityAudit`/`ViewOnlyAccess`: NO VERIFICADO |
| STS | NO VERIFICADO | El provider lo usa para `aws_caller_identity`; no se consulto su pagina |
| ECS Fargate (`compute_ecs`) | Si (Base) | https://docs.localstack.cloud/aws/services/ecs/ . Ejecuta contenedores en el Docker local (necesita socket); 57/88 ops. `readonlyRootFilesystem`, `user`, `capabilities` en el emulador: NO VERIFICADO |
| Cloud Map / servicediscovery | NO VERIFICADO | `enable_service_discovery = !use_emulator` |
| EKS (`compute_eks`) | Si, solo plan Ultimate | https://docs.localstack.cloud/aws/services/eks/ . k3d dentro de Docker; 43/70 ops; node groups necesitan ser creados explicitamente. `enable_eks` / `compute=eks` |
| ELBv2 ALB (`edge`) | Si (Base) | https://docs.localstack.cloud/aws/services/elb/ . 38/51 ops; APIs de certificados de listener implementadas; el trafico real por un listener HTTPS: NO VERIFICADO. Access logs a S3: NO VERIFICADO |
| WAFv2 (`edge`) | Si, solo plan Ultimate | https://docs.localstack.cloud/aws/services/waf/ . 31/59 ops; web ACL create/associate, logging config implementados; descubrimiento de managed rule groups NO implementado; `rate_based_statement` y reglas gestionadas: NO VERIFICADO. `enable_waf = !use_emulator`. La doc lo describe como uso offline, no proteccion real |
| ACM importacion (`edge`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/acm/ . `ImportCertificate` implementado |
| CloudWatch Logs (`compute_*`, `edge`) | Si (Hobby) | https://docs.localstack.cloud/aws/services/logs/ . `AssociateKmsKey` y retencion listados como implementados; semantica NO VERIFICADO |

Notas: con el emulador solo el plano de control se ejercita de forma fiable; los hallazgos de un escaner contra LocalStack
reflejan la configuracion declarada, no un servicio real (p. ej. el cifrado de RDS no esta activo).

## Pruebas offline
`tofu test` (en este directorio) ejecuta `plan` con proveedores simulados (`mock_provider`) para `compute=ecs` y `compute=eks`
y comprueba que `compute` invalido falla; no necesita credenciales ni red.

## Supuestos
- El nucleo se ejecuta en subredes app; la CDE aloja `acquirer` y RDS; `cde_ports=[9100]`. La boveda esta dentro de `core` (como en el compose actual), por eso el rol de `core` usa la llave KMS de la boveda.
- Variables de entorno de las tareas (`PAYLAB_VAULT_KMS_KEY`, `WEBHOOK_QUEUE_URL`, `MERCHANT_n_CREDENTIALS`) son una propuesta: el nucleo actual usa `VAULT_KEY`.
- El certificado del ALB es autofirmado (clave privada en el estado; solo laboratorio). Los nodos EKS en subredes CDE necesitan salida controlada o endpoints adicionales (sts, ec2, eks) que no se crean.
- `/tmp` escribible en Fargate via volumen efimero; permisos para usuario no root no verificados con las imagenes reales.
- Laboratorio: `force_destroy`, `deletion_protection=false`, `recovery_window=0`. En una cuenta real, invertirlos.
