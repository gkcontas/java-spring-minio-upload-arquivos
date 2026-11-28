# Upload e download de arquivos em object storage

Um serviço de arquivos sobre armazenamento compatível com S3 (MinIO), com os
metadados no PostgreSQL. Três caminhos de upload lado a lado — URL
pré-assinada direto para o storage, streaming pela aplicação em multipart do
S3 e o `multipart/form-data` de sempre — e dois de download, proxy e
redirecionamento.

O ponto não é "salvar um arquivo no bucket". É o que fica em volta: o que
precisa entrar na assinatura para a URL não virar uma porta aberta, como
passar 1 GB pela aplicação sem disco e com memória limitada, e como manter
banco e bucket coerentes sem uma transação em comum — confirmação,
reconciliação, órfãos, multipart abandonado e política de retenção.

## Tecnologias

- **Java 21** e **Spring Boot 3.5** (Web, Data JPA, Validation, Actuator)
- **AWS SDK for Java v2** (S3 e presigner) com o cliente HTTP Apache 5 — o
  mesmo código funciona contra S3 de verdade
- **MinIO** como object storage
- **PostgreSQL 16** com **Flyway**
- **JUnit 5**, **AssertJ** e **Testcontainers** nos testes
- **Docker Compose** para o ambiente local

## A API

| Método | Rota | O que faz |
|---|---|---|
| `POST` | `/files/uploads` | Inicia um upload pré-assinado: URL, método, cabeçalhos e expiração |
| `POST` | `/files/{id}/complete` | Confirma o upload pré-assinado conferindo o objeto |
| `POST` | `/files/stream?name=` | Upload com o corpo cru, em streaming para o storage |
| `POST` | `/files/form` | Upload `multipart/form-data` |
| `GET` | `/files/{id}` | Metadados |
| `GET` | `/files/{id}/content` | Download pela aplicação, com `Range` |
| `GET` | `/files/{id}/download` | `302` para uma URL pré-assinada de leitura |
| `DELETE` | `/files/{id}` | Exclusão lógica (`409` com legal hold) |
| `PUT` | `/files/{id}/legal-hold` | Liga ou desliga o legal hold |
| `POST` | `/maintenance/{job}` | Roda à mão um job agendado |

```bash
docker compose up -d
./gradlew bootJar
java -jar build/libs/object-storage-files-1.0.0.jar
```

Upload pré-assinado — a aplicação assina, o arquivo vai direto ao MinIO:

```bash
curl -s -X POST localhost:8080/files/uploads -H 'Content-Type: application/json' \
  -d '{"fileName":"nota.pdf","contentType":"application/pdf","sizeBytes":13264,"retentionDays":90}'

curl -X PUT -T nota.pdf -H 'Content-Type: application/pdf' -H 'If-None-Match: *' '<uploadUrl>'
curl -s -X POST localhost:8080/files/<fileId>/complete
```

Upload pela aplicação, com checksum opcional:

```bash
curl -s -X POST -T video.mp4 -H 'Content-Type: video/mp4' \
  -H "X-Content-SHA256: $(sha256sum video.mp4 | cut -d' ' -f1)" \
  'localhost:8080/files/stream?name=video.mp4&retentionDays=30'
```

Download, inteiro, por faixa ou por redirecionamento:

```bash
curl -s -o video.mp4 localhost:8080/files/<id>/content
curl -s -H 'Range: bytes=0-1048575' localhost:8080/files/<id>/content -o inicio.bin
curl -sL -o video.mp4 localhost:8080/files/<id>/download
```

## Upload pré-assinado

O cliente envia o arquivo direto ao storage; a aplicação não vê um byte. O
fluxo tem três passos: a aplicação grava a linha como `PENDING` e assina a URL,
o cliente faz o `PUT`, e o `complete` confirma.

**O que entra na assinatura é o que o storage cobra.** A URL é assinada com
`Content-Type`, `Content-Length` e `If-None-Match: *`. Tipo diferente ou
tamanho diferente do declarado: `403 SignatureDoesNotMatch`. Uma segunda
tentativa com a mesma URL depois do upload: `412 PreconditionFailed`. Sem
esses dois cabeçalhos assinados, a mesma URL aceita qualquer tamanho e
sobrescreve o objeto já confirmado quantas vezes quiser até expirar.

**Confirmar não é acreditar no cliente.** O `complete` faz `HEAD` no objeto e
compara tamanho e tipo com o declarado; antes do upload responde `409`, objeto
divergente vira `EXPIRED` com `422`. É idempotente: o cliente que repete depois
de um timeout recebe a mesma resposta.

**O host faz parte da assinatura.** Trocar `localhost` por `127.0.0.1` numa URL
já assinada dá `403`. Por isso há dois endpoints configurados: `endpoint`, por
onde a aplicação fala com o storage (pode ser um nome interno), e
`public-endpoint`, para o qual o presigner assina.

**O cliente que fecha a aba.** Quem envia o arquivo e nunca chama `complete`
deixa a linha `PENDING`. O reconciliador pega os pendentes cujo prazo passou
(validade da URL mais uma folga, porque a assinatura é verificada no início
do `PUT` e um upload grande termina depois) e decide pelo objeto: se ele está lá
e confere, `AVAILABLE`; se não, `EXPIRED`.

## Upload pela aplicação

Quando o arquivo precisa passar pela aplicação (inspeção, checksum, cliente sem
acesso ao storage), há duas formas de recebê-lo, e elas custam coisas muito
diferentes.

**Streaming (`/files/stream`).** O corpo da requisição é lido direto do socket
em partes de 8 MB e enviado como multipart upload do S3. Nada vai para o disco,
e a memória é limitada pelo tamanho da parte, não do arquivo: enquanto até 4
partes estão sendo enviadas, a próxima é lida do cliente — 5 buffers de 8 MB
por upload. Arquivo menor que uma parte vai num `PUT` simples.

O SHA-256 é calculado no caminho. Se o cliente mandou `X-Content-SHA256` e não
bate, o upload é abortado antes do `CompleteMultipartUpload`: o objeto
corrompido nunca chega a existir. O mesmo acontece no limite de tamanho, que é
verificado enquanto os bytes chegam (`413`), e quando o cliente desconecta.

**Formulário (`/files/form`).** Com `MultipartFile`, o Tomcat grava o arquivo
inteiro no diretório temporário antes de o controller rodar — só então começa
o envio ao storage. Tempo é recebimento *mais* envio, e disco é o tamanho do
arquivo. O limite padrão do Spring é 1 MB.

**ETag de multipart não é checksum.** O ETag de um objeto enviado em partes é
o MD5 dos MD5s das partes seguido de `-N`
(`"0d2033...b6-128"` para 1 GB em 128 partes). Quem compara ETag com o MD5 do
arquivo compara errado; o checksum fica numa coluna própria.

**Nome do arquivo fora da chave.** A chave é
`files/aaaa/mm/dd/<uuid>` — nada do que o cliente chama o arquivo vai para o
storage (`../../etc/passwd` é guardado como `passwd`, e só no banco). O nome
original volta no `Content-Disposition` com `filename*=UTF-8''` (RFC 5987),
que carrega acento, aspas e espaços sem quebrar o cabeçalho.

## Download

**Proxy (`/content`).** A aplicação abre o objeto e copia para a resposta com
`StreamingResponseBody`; o `Range` é repassado ao storage, então retomar um
download ou pular para o meio de um vídeo lê só o trecho pedido (`206`, com
`Content-Range`; faixa fora do arquivo, `416`). O stream do SDK é fechado
sempre: um download que esquece de fechar prende uma conexão do pool para
sempre.

Duas configurações importam aqui, e as duas aparecem nos números:

- `StreamingResponseBody` roda no executor assíncrono do Spring MVC. Sem
  virtual threads, é o `applicationTaskExecutor` auto-configurado, com **8
  threads**: o nono download simultâneo espera um dos oito terminar. O projeto
  liga `spring.threads.virtual.enabled`.
- O timeout de requisição assíncrona do Tomcat é **30 s**. Um download lento
  que passa disso é cortado — e como os cabeçalhos já saíram com `200`, o
  cliente recebe um arquivo truncado. O projeto configura 30 minutos.

**Redirecionamento (`/download`).** `302` para uma URL pré-assinada de GET,
válida por 5 minutos, com `response-content-disposition` para o storage
devolver o nome original. A aplicação só assina; banda e conexão ficam com o
storage.

## Banco e storage sem transação em comum

Nenhum método do serviço é `@Transactional`: as chamadas ao storage duram o
tempo do upload, e uma transação em volta delas prenderia uma conexão do pool
por minutos. A ordem das etapas foi escolhida para que uma queda no meio deixe
algo que um job sabe consertar:

| Fluxo | Ordem | Se cair no meio |
|---|---|---|
| Pré-assinado | linha `PENDING`, depois a URL | o reconciliador resolve pelo objeto |
| Streaming | objeto completo, depois a linha | objeto órfão; o varredor apaga por idade |
| Exclusão | marca `DELETED`, depois o expurgo apaga o objeto e marca `object_removed_at` | repetir é seguro: `DELETE` no S3 é idempotente |

Mudanças de estado que podem disputar com um job (`complete` × reconciliador,
exclusão × legal hold) são `UPDATE ... WHERE status = 'PENDING'` (ou
`AND legal_hold = false`), não ler a entidade, mudar e salvar. A linha fica
como lápide depois da exclusão.

## Jobs de manutenção

Agendados em produção, desligados nos testes (que os disparam à mão e afirmam
sobre o estado que eles mesmos criaram). Todos são idempotentes; com mais de
uma instância precisariam de um lock como o ShedLock, mas rodar duas vezes
custa trabalho, não correção.

| Job | O que faz |
|---|---|
| `reconcile-pending` | Pendentes com prazo vencido viram `AVAILABLE` ou `EXPIRED` conforme o objeto |
| `purge` | Retenção vencida (sem legal hold) vira `DELETED`; objetos de `DELETED` e `EXPIRED` são apagados em lote, até 1000 chaves por `DeleteObjects` |
| `sweep-orphans` | Objetos sem linha, mais velhos que 1 h, comparando as chaves com o banco 1000 por vez |
| `abort-stale-multipart` | Multipart uploads iniciados há mais de 24 h e nunca completados |

**Multipart abandonado é armazenamento invisível.** As partes de um upload
que não foi completado nem abortado não aparecem no `ListObjects`, mas ocupam
espaço. O abort no `finally` cobre exceção, checksum, limite e cliente que
desconecta; só a queda do processo escapa, e é para isso que serve o
limpador. No S3 a alternativa é uma regra de lifecycle
`AbortIncompleteMultipartUpload` no bucket; o MinIO expira uploads pendentes
sozinho depois de 24 h.

Num bucket com milhões de objetos, varrer tudo pelo `ListObjects` é caro; ali o
varredor daria lugar ao S3 Inventory ou a notificações de evento.

## Testes

36 testes, com PostgreSQL e MinIO reais via Testcontainers em containers
singleton:

- **pré-assinado:** fluxo completo, tipo errado e tamanho errado (`403`),
  reuso da URL (`412`), URL expirada, host trocado, `complete` antes do upload
  e com objeto divergente, limite de tamanho, mensagens de validação;
- **streaming:** `PUT` simples x multipart (ETag `-3`), tamanho múltiplo exato
  da parte, partes em paralelo x sequenciais gerando o mesmo objeto, checksum
  divergente sem objeto nem multipart pendente, limite de tamanho, cliente que
  desconecta, falha de uma parte com outras em andamento, nome com caminho,
  formulário;
- **download:** `Content-Disposition` com acento e aspas, `Range` (`206`,
  sufixo, `416`), redirecionamento servido pelo storage, pendente e inexistente;
- **jobs:** os três casos do reconciliador, retenção com legal hold, exclusão
  lógica, lote x um a um, órfãos, multipart abandonado.

```bash
./gradlew clean build
```

## Resultados

**Setup:** uma única sessão; jar empacotado em JDK 21 (Corretto 21.0.5) com
`-Xmx256m`, daemon do Gradle parado; PostgreSQL 16 e MinIO no Docker na mesma
máquina (12 CPUs); clientes com `curl`. Os dados do MinIO ficaram em `tmpfs`
(`docker-compose.bench.yml`), para que o número medido seja o caminho da
aplicação e não o disco da máquina. Cada medição foi precedida de aquecimento
descartado e de `sync`; arquivo de 1 GB aleatório.

### Upload de 1 GB

| Caminho | Tempo | Passa pela aplicação | Disco temporário |
|---|---|---|---|
| pré-assinado, direto ao storage | **1,5 s** | 0 bytes | 0 |
| streaming, 4 partes em paralelo | **3,4 s** | 1 GB | 0 |
| streaming, 1 parte em voo | 5,4 s | 1 GB | 0 |
| formulário (`MultipartFile`) | 7,5 s | 1 GB | **1 GB** |

Os tempos variaram menos de 0,2 s entre as repetições (seis no pré-assinado e
no streaming paralelo, três no streaming com uma parte, duas no formulário).
No formulário,
4,3 s dos 7,5 s são o Tomcat gravando o arquivo no diretório temporário, antes
de o controller começar; o envio ao storage só começa depois. Com uma parte em
voo, cada parte espera o storage persisti-la e responder antes de a seguinte
ser enviada; com quatro, o mesmo upload leva 37% menos tempo, ao custo de 40 MB
de buffers por upload em vez de 16 MB. Os quatro caminhos
rodaram com heap máximo de 256 MB.

### Download de 1 GB

| Caminho | Tempo |
|---|---|
| proxy pela aplicação (`/content`) | 1,0 s |
| redirecionamento para URL pré-assinada | 0,54 s |
| `Range` com o último 1 MB, pelo proxy | 16 ms |

### Downloads simultâneos e timeout

16 downloads simultâneos de 64 MB pelo proxy, cada cliente limitado a 16 MB/s:

| Executor | Primeiro byte (8 primeiros) | Primeiro byte (8 últimos) |
|---|---|---|
| virtual threads | ≤ 0,06 s | ≤ 0,06 s |
| `applicationTaskExecutor` padrão (8 threads) | ≤ 0,05 s | **3,0 – 3,4 s** |

Download de 64 MB a 1,5 MB/s: com o timeout assíncrono em 30 minutos, chega
inteiro em 37 s. Com 30 s (o padrão do Tomcat), a conexão é encerrada com
66,1 MB de 67,1 MB entregues sob um `200` — o `curl` acusa transferência
parcial; um cliente que não confere o tamanho guarda um arquivo quebrado.

### O que a assinatura barra

| Tentativa contra uma URL pré-assinada | Resposta do MinIO |
|---|---|
| `Content-Type` diferente | `403 SignatureDoesNotMatch` |
| um byte a mais | `403 SignatureDoesNotMatch` |
| sem `If-None-Match` | `400 AccessDenied` |
| host trocado | `403 SignatureDoesNotMatch` |
| mesma URL depois do upload | `412 PreconditionFailed`, conteúdo intacto |
| URL assinada **sem** tamanho e sem `If-None-Match` | `200` para 10 MB, e `200` de novo sobrescrevendo |

### Consistência e retenção

| Situação | Resultado |
|---|---|
| reconciliação: enviado sem `complete`, nunca enviado, objeto divergente | 1 `AVAILABLE`, 2 `EXPIRED`; o divergente sai no expurgo seguinte |
| 5 objetos gravados direto no bucket, sem linha | varredor removeu os 5, manteve os conhecidos |
| cliente desconecta no meio de um streaming de 1 GB | 1 multipart pendente durante, 0 depois, nenhuma linha |
| `kill -9` na aplicação no meio de um streaming de 1 GB | 1 multipart pendente com **296 MB** em partes, invisível no `ListObjects`; o limpador abortou e reportou os 296 MB |
| expurgo de 2000 arquivos com retenção vencida, em lote | **2 chamadas, 430 ms** |
| o mesmo, um `DeleteObject` por arquivo | 2000 chamadas, 7,4 s |

## Decisões e limites

- O `minio/minio` oficial deixou de ser publicado no Docker Hub; o projeto usa
  a imagem da Bitnami com tag fixa. O entrypoint dela sobe o MinIO uma vez em
  segundo plano para se configurar e depois reinicia, então o healthcheck do
  compose e a espera do Testcontainers aguardam o fim dessa configuração.
- O bucket é criado na subida para o projeto rodar com um comando; em produção,
  bucket, lifecycle e políticas são infraestrutura como código, e a credencial
  da aplicação não deveria poder criar bucket.
- A memória do streaming é por upload: N uploads simultâneos ocupam
  N × 5 × 8 MB. Um limite global de uploads em andamento seria o próximo passo.
- Sem autenticação: o dono do arquivo seria mais uma coluna e mais uma
  condição nos `UPDATE`s, sem mudar nada do que o projeto mostra.
