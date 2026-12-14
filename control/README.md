# control (plano de control de PayLab)

API Go + panel estatico. Un solo proceso, escucha en :9300 (red `mgmt`/`app`). Todo dato es falso; es un laboratorio local.

## Ejecucion
- Imagen: `docker build -f control/Dockerfile -t paylab-control:dev .` (contexto = raiz del repo; `Dockerfile.nopanel` para pruebas sin panel).
- Piezas del compose: ver `compose.snippet.yml`: `control`, `dockerproxy` (HAProxy, `dockerproxy.haproxy.cfg`) y `panelproxy` (nginx, `panelproxy.nginx.conf`, unico con puerto publicado: `127.0.0.1:8090`).
- Tests: `go vet ./... && gofmt -l . && go test -race ./...`.

## Salida a internet
`control` no necesita ruta a internet en ejecucion. Solo habla con `dockerproxy`, `core`, `merchantsim` (y OpenTofu contra el emulador). `tofu init` requiere un espejo local de providers (`TOFU_PLUGIN_DIR`).

## Modelo de amenaza
Protege:
- Nadie sin `LAB_CONTROL_TOKEN` (>= 24 car., comparacion en tiempo constante, limite de fallos por IP) usa la API.
- El socket de Docker solo lo monta `dockerproxy`. Su `haproxy.cfg` deja pasar unicamente: listar contenedores del proyecto (`GET /containers/json` con filtro de etiqueta `paylab`), inspect, start/stop/restart, logs y stats. Todo lo demas es 403 (create, exec, attach, update, rename, kill, delete, archive, images, volumes, networks, info, build, events...), tambien con prefijo `/v1.xx`, rutas con `%` o `//`, cuerpos y upgrades.
- El codigo de `control` aplica ademas una lista blanca de servicios y nunca actua sobre `control`, `dockerproxy` ni `db` (403).
- `control` esta en redes sin salida a internet y sin puertos; el panel se publica solo por `panelproxy` en loopback.
- Logs sin tokens ni claves; los logs de contenedores se redactan antes de devolverlos.

No protege:
- El proxy no distingue a que proyecto pertenece un `{id}`; un control comprometido podria reiniciar/parar o leer logs de cualquier contenedor del host (la restriccion por proyecto es solo del codigo y del filtro de la lista). `start/stop` de contenedores ajenos sigue siendo posible.
- Quien acceda al socket del host o al grupo `docker` (usuario local) elude todo esto. El proxy corre con el GID del socket.
- `/api/access` entrega las claves de laboratorio a quien tenga el token de control: el token es la llave maestra del lab.
- Con el puerto publicado, el limite por IP ve la IP del gateway (de nginx/Docker), no la del cliente real.
- No hay TLS en loopback ni autenticacion multiusuario. OpenTofu ejecuta el codigo de `infra/`: lo que haya ahi corre con los permisos de `control` sobre el emulador.
