# E-commerce Microservices

Sistema de pedidos em microserviços com **Java 21 e Spring Boot 3**, comunicação assíncrona via **RabbitMQ** e consistência garantida pelo padrão **Transactional Outbox**.

O projeto simula o fluxo de um e-commerce: o cliente cria um pedido, o estoque é reservado (ou o pedido é rejeitado) e o cliente é notificado, sem que nenhum serviço chame outro diretamente.

<!-- Quando tiver o GIF da demonstração do Outbox, descomente a linha abaixo:
![Demonstração do Outbox com o RabbitMQ parado](docs/outbox-demo.gif)
-->

## Sumário

- [Arquitetura](#arquitetura)
- [Fluxo de um pedido](#fluxo-de-um-pedido)
- [Quando uma mensagem falha](#quando-uma-mensagem-falha)
- [Decisões de projeto](#decisões-de-projeto)
- [Stack](#stack)
- [Como rodar](#como-rodar)
- [Testando o fluxo](#testando-o-fluxo)
- [Testes automatizados](#testes-automatizados)
- [Solução de problemas](#solução-de-problemas)
- [Limitações conhecidas](#limitações-conhecidas)
- [Roadmap](#roadmap)
- [Estrutura do repositório](#estrutura-do-repositório)

Para os detalhes técnicos (modelo de dados, contratos dos eventos, filas e decisões descartadas), veja o [ARQUITETURA.md](ARQUITETURA.md).

## Arquitetura

| Serviço | Porta | Banco | Responsabilidade |
|---|---|---|---|
| `order-service` | 8081 | `orders` | Cria e consulta pedidos, confirma ou cancela conforme o resultado do estoque |
| `inventory-service` | 8082 | `inventory` | Cadastra estoque, reserva itens e responde com sucesso ou rejeição |
| `notification-service` | 8083 | nenhum | Notifica o cliente sobre o resultado (hoje, registra no log) |

```mermaid
flowchart LR
    Client([Cliente]) -->|HTTP| Order[order-service]
    Order --> OrderDB[(Postgres: orders)]
    Order -->|order.created| MQ{{RabbitMQ<br/>orders.exchange}}
    MQ -->|order.created| Inventory[inventory-service]
    Inventory --> InventoryDB[(Postgres: inventory)]
    Inventory -->|stock.reserved / stock.rejected| MQ
    MQ -->|stock.reserved / stock.rejected| Order
    MQ -->|stock.reserved / stock.rejected| Notification[notification-service]
```

Cada serviço tem o seu próprio banco e nunca acessa o banco do outro. Toda a comunicação entre eles acontece por eventos.

### Eventos

Exchange: `orders.exchange` (tipo topic).

| Evento | Routing key | Produtor | Consumidores |
|---|---|---|---|
| `OrderCreated` | `order.created` | order-service | inventory-service |
| `StockReserved` | `stock.reserved` | inventory-service | order-service, notification-service |
| `StockRejected` | `stock.rejected` | inventory-service | order-service, notification-service |

A routing key descreve o **evento**, e não quem o consome. Cada consumidor declara a sua própria fila ligada à mesma chave, então adicionar um novo consumidor não exige mudar o produtor.

## Fluxo de um pedido

```mermaid
sequenceDiagram
    participant C as Cliente
    participant O as order-service
    participant R as RabbitMQ
    participant I as inventory-service
    participant N as notification-service

    C->>O: POST /order
    O->>O: grava pedido PENDING e evento no outbox (mesma transação)
    O-->>C: resposta imediata
    O->>R: relay publica order.created
    R->>I: order.created
    I->>I: ignora se o eventId já foi processado
    I->>I: trava as linhas, valida todos os itens e reserva ou rejeita
    I->>I: grava resultado no outbox (mesma transação da reserva)
    I->>R: relay publica stock.reserved ou stock.rejected
    R->>O: confirma ou cancela o pedido
    R->>N: registra a notificação
```

1. O cliente cria o pedido. Ele é salvo como `PENDING` e a resposta volta na hora, sem esperar o estoque.
2. O estoque recebe `OrderCreated`, soma as quantidades por produto, trava as linhas e valida **todos** os itens antes de alterar qualquer um.
3. Se tudo cabe, reserva e publica `StockReserved`. Se qualquer item falha, não altera nada e publica `StockRejected` com o motivo.
4. O `order-service` muda o pedido para `CONFIRMED` ou `CANCELLED`, e o `notification-service` registra a notificação.

Por isso a resposta do `POST` é sempre a mesma, e o resultado real aparece depois, no status do pedido. Isso é consistência eventual: por alguns instantes o pedido fica `PENDING`.

## Quando uma mensagem falha

As filas do `order-service` e do `inventory-service` têm uma **dead letter queue** (DLQ). O desenho é este:

```
mensagem -> o listener falha -> retry com espera crescente
                                      |
                          esgotou as tentativas? -> fila morta (*.dlq), com o corpo preservado
```

| Fila de trabalho | Fila morta |
|---|---|
| `inventory.order-created.queue` | `inventory.order-created.dlq` |
| `order.stock-reserved.queue` | `order.stock-reserved.dlq` |
| `order.stock-rejected.queue` | `order.stock-rejected.dlq` |

- Cada fila de trabalho aponta para o exchange `orders.dlx` (do tipo direct), que entrega a mensagem rejeitada na fila morta correspondente.
- Uma mensagem malformada (JSON que não converte para o evento) não adianta tentar de novo, então vai direto para a fila morta.
- Para investigar, abra o painel do RabbitMQ, entre na fila `.dlq`, use *Get messages* e leia o cabeçalho `x-death`, que mostra de qual fila a mensagem veio e por que morreu.
- O reprocessamento é **manual**: quem opera o sistema inspeciona a fila morta e decide o que fazer.

## Decisões de projeto

| Decisão | Motivo |
|---|---|
| **Banco por serviço** | Os serviços ficam independentes e só se conhecem pelos eventos |
| **Saga coreografada** | Não há serviço orquestrador, cada um reage aos eventos dos outros |
| **Transactional Outbox** (pedido e estoque) | O evento é gravado na mesma transação do dado de negócio e publicado depois por um relay. Elimina a corrida entre publicar e fazer commit, e o evento não se perde se a aplicação cair |
| **Consumidores idempotentes** | O RabbitMQ entrega "pelo menos uma vez". O estoque guarda o `eventId` em `processed_events`, e o pedido ignora quem já saiu de `PENDING` |
| **Lock pessimista no estoque** | `SELECT ... FOR UPDATE` ordenado por `product_id` evita reservar o último item duas vezes e evita deadlock entre pedidos que dividem produtos |
| **Reserva "tudo ou nada"** | Valida todos os itens antes de reservar qualquer um, então não há nada a desfazer |
| **Rejeição não é exceção** | Falta de estoque é um resultado de negócio. Lançar exceção desfaria a transação e faria o RabbitMQ reentregar a mensagem para sempre |
| **Dead letter queue com retry** | Uma falha técnica persistente não trava a fila nem se perde: depois das tentativas, a mensagem vai para a fila morta, onde pode ser inspecionada |
| **Regras de negócio nas entidades** | `Order` e `Stock` não têm setters. O estado só muda por métodos como `confirm()`, `cancel()`, `reserve()` e `release()`, que protegem as regras |
| **DTOs separados das entidades** | A API nunca expõe a entidade, e o request só carrega o que o cliente pode decidir. Os itens do pedido saem como `OrderItemResponse`, convertidos dentro da transação do service |
| **Erros no formato `ProblemDetail` (RFC 7807)** | Um formato padrão da plataforma, em vez de um inventado |
| **Eventos duplicados em cada serviço** | Sem biblioteca compartilhada, para os serviços não dependerem das mesmas versões. O contrato é o JSON |
| **Entidade recebe o DTO no construtor** | Menos código no service. O custo é a entidade conhecer o pacote de requests |

## Stack

- Java 21, Spring Boot 3.3.5, Maven multi-módulo
- Spring Web, Spring Data JPA, Bean Validation
- PostgreSQL com Flyway (migrations versionadas)
- RabbitMQ com Spring AMQP (mensagens em JSON)
- springdoc-openapi (Swagger UI)
- Spring Boot Actuator e Micrometer Prometheus
- JUnit 5, AssertJ, Mockito e Testcontainers (Postgres e RabbitMQ)
- Lombok
- Docker Compose e GitHub Actions (CI)

## Como rodar

### Opção 1: Docker Compose (recomendada)

Só precisa do Docker. Ele sobe os três serviços, os dois bancos e o RabbitMQ.

1. Crie o arquivo de credenciais a partir do modelo:

   ```bash
   cp .env.example .env
   ```

   Edite o `.env` se quiser outra senha (o `.env` não vai para o Git).

2. Suba tudo:

   ```bash
   docker compose up --build
   ```

   O primeiro build baixa as dependências e demora alguns minutos. Quando os três serviços logarem a subida do Tomcat, o sistema está pronto.

3. Confira a saúde dos serviços:

    - http://localhost:8081/actuator/health
    - http://localhost:8082/actuator/health
    - http://localhost:8083/actuator/health

### Opção 2: serviços pela IDE

Útil para desenvolver e depurar. Pré-requisitos: JDK 21, Maven, Docker e PostgreSQL local.

1. Crie dois bancos vazios (um comando por vez, pois o `CREATE DATABASE` não funciona dentro de transação):

   ```sql
   CREATE DATABASE orders;
   CREATE DATABASE inventory;
   ```

2. Crie o `.env` na raiz com `DB_USER` e `DB_PASSWORD`. Os serviços o leem automaticamente. Se a porta do seu Postgres não for `5432`, ajuste a `DB_URL` no `application.yml` de cada serviço.

3. Suba só o RabbitMQ:

   ```bash
   docker compose up -d rabbitmq
   ```

4. Suba os serviços, nesta ordem (o estoque primeiro, para a sua fila já existir):

   ```bash
   mvn -pl inventory-service spring-boot:run
   mvn -pl order-service spring-boot:run
   mvn -pl notification-service spring-boot:run
   ```

### Endereços úteis

- Swagger do pedido: http://localhost:8081/swagger-ui.html
- Swagger do estoque: http://localhost:8082/swagger-ui.html
- Painel do RabbitMQ: http://localhost:15672 (usuário `guest`, senha `guest`)

## Testando o fluxo

### Cadastrar produtos

`POST /stock` no `inventory-service`:

```json
{
  "productId": "7c9e6679-7425-40de-944b-e07fc1f90ae7",
  "available": 10
}
```

```json
{
  "productId": "b2c3d4e5-1111-4222-8333-944455556666",
  "available": 3
}
```

### Pedido que cabe no estoque

`POST /order` no `order-service`. O pedido deve virar `CONFIRMED`.

```json
{
  "customerId": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "items": [
    { "productId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "quantity": 2, "unitPrice": 49.90 },
    { "productId": "b2c3d4e5-1111-4222-8333-944455556666", "quantity": 1, "unitPrice": 15.50 }
  ]
}
```

O total é `115.30`, e o estoque passa a ter `available` 8 e 2, com `reserved` 2 e 1.

### Pedido que não cabe

O segundo produto tem 3 unidades e o pedido pede 5. O pedido deve virar `CANCELLED`, e **nenhum** estoque pode mudar, nem o do primeiro item, que sozinho caberia.

```json
{
  "customerId": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "items": [
    { "productId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "quantity": 1, "unitPrice": 49.90 },
    { "productId": "b2c3d4e5-1111-4222-8333-944455556666", "quantity": 5, "unitPrice": 15.50 }
  ]
}
```

### Consultar o resultado

Use o `id` devolvido pelo `POST` em `GET /order/{id}`. Espere cerca de um segundo, porque a decisão é assíncrona. A resposta traz o pedido com a lista de itens.

### Demonstração do Outbox: o broker cai no meio

Este é o teste que mostra o que o padrão resolve.

1. Pare o broker: `docker compose stop rabbitmq`.
2. Crie um pedido que caiba no estoque. O `POST` ainda responde normalmente.
3. No banco `orders`, a linha de `outbox_events` fica com `published_at` vazio, e o pedido fica `PENDING`.
4. Suba o broker de novo: `docker compose start rabbitmq`.
5. Em poucos segundos o relay publica o evento, o estoque reserva e o pedido vira `CONFIRMED`, sem ninguém reenviar nada.

### Validação e erros

Lista de itens vazia, quantidade zero ou campos ausentes devolvem `400` com os campos inválidos. Um pedido inexistente devolve `404`, e cadastrar o mesmo produto duas vezes no estoque devolve `409`.

## Testes automatizados

```bash
mvn test      # testes unitários, rápidos e sem Docker
mvn verify    # unitários + integração (exige o Docker rodando)
```

### Unitários

| Classe | O que cobre |
|---|---|
| `StockTest` | Criação do estoque, reserva (caso limite, falha sem alterar o estado, acúmulo) e liberação |
| `OrderTest` | Criação, cálculo do total, vínculo dos itens, transições de status e proteção da lista de itens |
| `OutboxEventTest` | Criação do evento e marcação como publicado (nos dois serviços) |
| `StockServiceTest` | Reserva, rejeição por falta de saldo e por produto inexistente, soma do mesmo produto em duas linhas e idempotência, com Mockito |
| `OrderServiceTest` | Criação com gravação no outbox, consulta, e `confirm`/`cancel` idempotentes, com Mockito |

As regras de negócio vivem nas entidades, então os testes mais importantes rodam sem Spring e sem banco, em milissegundos.

### Integração (Testcontainers)

Sobem um Postgres e um RabbitMQ de verdade em containers e exercitam o que os mocks não alcançam: o Flyway com `ddl-auto: validate`, a transação real, o relacionamento do pedido com os itens, o lock do banco e a publicação no broker.

| Classe | O que prova |
|---|---|
| `OrderPersistenceIT` | Pedido, itens vinculados e evento do outbox gravados juntos, total com duas casas, status e data de criação, e a persistência de `confirm` e `cancel` no banco |
| `StockServiceIT` | Reserva e rejeição gravadas no banco, resultado no outbox e em `processed_events`, o mesmo `eventId` entregue duas vezes reservando uma só vez, **pedidos simultâneos nunca reservando mais do que o saldo** (a prova do lock pessimista) e o cadastro sem sobrescrever o estoque existente |
| `OutboxRelayIT` | O relay publica os pendentes do mais antigo para o mais novo, como JSON bruto, respeita o limite de 50 por ciclo, interrompe o lote quando o broker falha e retoma no ciclo seguinte |

Os testes de integração usam o Testcontainers 1.21.4. Versões mais antigas não funcionam com o Docker Engine 29 ou mais novo (erro `Could not find a valid Docker environment`).

## Solução de problemas

| Sintoma | Causa e solução |
|---|---|
| `PRECONDITION_FAILED - inequivalent arg 'x-dead-letter-exchange'` ao subir um serviço | O RabbitMQ não altera os argumentos de uma fila que já existe. Apague a fila antiga pelo painel (aba *Queues*, botão *Delete*) ou recrie o broker com `docker compose rm -sf rabbitmq` e `docker compose up -d rabbitmq` |
| A senha do banco mudou no `.env`, mas o serviço continua recusando | A senha só é aplicada na primeira criação do volume. Rode `docker compose down -v` (isso apaga os dados) |
| `port is already allocated` | Outro programa usa a porta (por exemplo, um Postgres local). Troque a porta publicada no `docker-compose.yml` |
| `Could not find a valid Docker environment` nos testes | O Docker Desktop precisa estar aberto, e o Testcontainers deve estar na versão 1.21.4 ou mais nova |
| O pedido fica `PENDING` por mais de alguns segundos | Veja o painel do RabbitMQ: mensagens acumuladas indicam listener parado, e mensagens na `.dlq` indicam falha no processamento |

## Limitações conhecidas

Dizer o que o projeto não faz faz parte do projeto.

- **Entrega "pelo menos uma vez".** Se a aplicação cair entre enviar e marcar como publicado, a mensagem sai duas vezes. Os consumidores são idempotentes, então isso não gera efeito colateral.
- **O relay assume uma instância por serviço.** Com várias instâncias seria preciso `FOR UPDATE SKIP LOCKED` na consulta do lote.
- **Sem confirmação do broker.** O relay marca como publicado depois de enviar, sem esperar o publisher confirm do RabbitMQ.
- **O reprocessamento da fila morta é manual.** Ninguém consome as filas `.dlq`: quem opera o sistema inspeciona e decide.
- **O `notification-service` não tem DLQ.** Ele só registra log, então uma mensagem perdida ali não afeta pedido nem estoque.
- **O retry roda dentro da thread do consumidor.** Enquanto uma mensagem espera entre as tentativas, as outras da mesma fila esperam atrás dela. Uma fila de retry com TTL evitaria isso.
- **A tabela de outbox nunca é limpa.** Linhas publicadas ficam acumulando.
- **A notificação só escreve no log.** Os eventos carregam apenas o `orderId`, e não há dados do cliente. O consumidor também não guarda o `eventId`, então uma entrega repetida gera uma linha de log repetida.
- **A listagem de pedidos carrega os itens um pedido por vez** (o problema de N+1 consultas). Um `join fetch` resolveria se a lista crescer.
- **O preço vem do cliente.** Não existe catálogo de produtos nem de clientes.
- **Sem autenticação.**

## Roadmap

- [x] Testes unitários das entidades e dos services (Mockito)
- [x] Testes de integração com Testcontainers, incluindo concorrência no lock do estoque
- [x] Teste de integração do relay do outbox publicando no RabbitMQ
- [x] `docker compose up --build` subindo os três serviços, os bancos e o RabbitMQ
- [x] Retry com backoff e dead letter queue (pedido e estoque)
- [ ] Dead letter queue no `notification-service`
- [ ] Publisher confirms e `SKIP LOCKED` no relay, mais limpeza do outbox
- [ ] Métricas no Prometheus e painel no Grafana
- [ ] Correlation ID nos logs entre serviços

## Estrutura do repositório

```
ecommerce-microservices/
├── pom.xml                  # parent multi-módulo
├── docker-compose.yml
├── .env.example             # modelo das credenciais (o .env real não vai para o Git)
├── .github/workflows/ci.yml
├── docs/
├── order-service/
│   └── src/main/java/com/portfolio/order/
│       ├── controller/  service/  repository/  entity/  enums/
│       ├── dtos/request  dtos/response
│       ├── exception/
│       └── messaging/   (config, event, listener, outbox, publisher)
├── inventory-service/
│   └── src/main/java/com/portfolio/inventory/
│       └── (mesma organização, com StockService e o lock no repository)
└── notification-service/
    └── src/main/java/com/portfolio/notification/
        └── (service e messaging, sem banco nem API)
```