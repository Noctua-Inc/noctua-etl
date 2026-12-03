# noctua-etl

## Exemplo de estrutura no S3

```text
noctua-s3/
└── são_paulo_tech_school/
├── 01-bronze/{hostname}/
│   ├── {hostname}_yyyy-MM-dd_HH-mm.csv               
│   └── {hostname}_processos_yyyy-MM-dd_HH-mm.csv       
├── 02-silver/{hostname}/
│   ├── {hostname}_yyyy-MM-dd_HH-mm.csv                
│   ├── {hostname}_historico.csv                       
│   ├── {hostname}_processos_..._silver.csv            
│   └── {hostname}_processos_..._quarentena.csv        
├── 03-gold/
│   ├── {hostname}/
│   │   ├── monitoramento/{historico,atual}.json       
│   │   ├── previsoes.json                            
│   │   ├── correlacao/resumo.json                 
│   │   ├── processos/latest.json                    
│   │   └── monitoramentoComponentes/*_registros.json   
│   ├── previsoes/resumo.json                          
│   └── alertas.json
└── 04-controle/{hostname}/jira/
    ├── medidos.json
    └── preditivos.json
```

- **Bronze** guarda os CSVs brutos de métricas e de processos enviados pelo script de captura.
- **Silver** guarda o último lote tratado e o histórico de sete dias por mainframe. O histórico tem uma linha por minuto com as médias de CPU, RAM e ocupação do disco.
- **Gold** guarda os produtos por mainframe e os consolidados da empresa.

## Módulos da ETL

- `bronze2silver/` trata os CSVs de métricas e atualiza o histórico. Para os CSVs de processos, grava
  o lote padronizado em `empresa/02-silver/{hostname}/..._silver.csv` e as linhas rejeitadas em
  `..._quarentena.csv`.
- `silver2gold/` gera as previsões a partir do histórico e publica
  `empresa/03-gold/{hostname}/processos/latest.json` a partir dos lotes de processos da Silver.
  Também gera os alertas da dashboard a partir dos lotes individuais de métricas da Silver.

Em cada módulo, `mvn package` gera o JAR com dependências em `target/`. O handler
`com.noctua.conection.lambda.EntradaLambda::handleRequest` encaminha os eventos do S3 conforme a chave do arquivo.
Na execução manual com `java -jar`, acrescente `processos` após o nome do JAR para processar o último lote de processos.

## Alertas da dashboard

A Lambda Silver2Gold recebe o lote `{empresa}/02-silver/{hostname}/{hostname}_yyyy-MM-dd_HH-mm.csv`.
Ela lê o hostname da pasta e consulta os limites percentuais de CPU, RAM, DISCO e SWAP no MySQL
para esse mainframe e essa empresa. Cada captura usa o `Timestamp` da linha no fuso
`America/Sao_Paulo`, com os segundos preservados. A razão social e o `id` do mainframe vêm do cadastro.
O prefixo da empresa precisa corresponder exatamente ao nome da pasta no S3. Prefixos
compartilhados por mais de uma empresa geram erro para evitar misturar seus alertas.

Um valor estritamente fora do intervalo gera um alerta. Componentes sem parâmetros são ignorados.
Quando só um limite foi cadastrado, a ETL compara com esse limite e publica o outro como `null`.
O desvio é a distância em pontos percentuais ao limite ultrapassado. Desvios abaixo de 5 são
`MODERADA`, de 5 até menos de 10 são `ALTA` e a partir de 10 são `CRITICA`.
O `id_alerta` combina o ID da empresa, o ID do mainframe, a chave Silver, o ID e o tipo do
componente e a linha do CSV. A primeira captura está na linha 2.

A ETL cria `{empresa}/03-gold/alertas.json` no primeiro lote, inclusive quando o resultado for
`{"alertas":[]}`. Em seguida, acrescenta somente IDs novos ao mesmo documento. A leitura obtém
o conteúdo e o ETag da mesma versão. Se uma gravação simultânea provocar conflito, a Lambda
relê o documento e refaz a união antes de gravar. Falhas de alertas são registradas com
a chave do lote e sinalizadas à Lambda para nova tentativa. Registros antigos sem `id_alerta`
são preservados. A deduplicação por ID se aplica aos registros identificados.

O `noctua-java` é responsável pela abertura de chamados no Jira e pelos arquivos de controle
em `04-controle/{hostname}/jira/`. A ETL deixou de usar
`04-controle/{hostname}/alertas/yyyy-MM-dd.json` e de publicar o antigo
`03-gold/alertas/resumo.json`. Objetos existentes permanecem no bucket.

### Configuração da Lambda na AWS

- Confira qual versão do `noctua-java` está implantada. A versão legada grava `03-gold/alertas.json`
  antes de abrir chamados. Para transferir a escrita à ETL, coordene a publicação de uma versão
  dedicada ao Jira. Retirar somente a permissão de escrita da versão legada interrompe a abertura
  de chamados após o erro de publicação na Gold.
- As notificações existentes de `_historico.csv` e `_silver.csv` continuam atendendo históricos e
  processos. Para os lotes medidos, use `s3:ObjectCreated:*` com o prefixo literal
  `{empresa}/02-silver/` e um filtro por sufixo de `0.csv` a `9.csv`, quando esses filtros
  estiverem disponíveis. O sufixo genérico `.csv` se sobrepõe aos filtros existentes.
  Remova a notificação legada de `04-controle/{hostname}/alertas/` destinada à Silver2Gold.
  A política da Lambda deve permitir `lambda:InvokeFunction` pelo bucket para as notificações diretas.
  [Filtros de notificações do S3](https://docs.aws.amazon.com/AmazonS3/latest/userguide/notification-how-to-filtering.html)
- A role da Lambda precisa de `s3:GetObject` para os lotes Silver e o consolidado,
  `s3:PutObject` para `*/03-gold/alertas.json` e `s3:ListBucket` no bucket para que a
  leitura de um consolidado inexistente retorne 404. Mantenha o acesso MySQL existente,
  incluindo leitura de `empresa`, `mainframe`, `parametro` e `componente`.
  [Leitura de objetos](https://docs.aws.amazon.com/AmazonS3/latest/API/API_GetObject.html)
  [Gravações condicionais](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html)
- Mantenha ou habilite o versionamento no bucket e conceda `s3:GetObjectVersion` para os
  lotes Silver. O handler usa a versão do evento quando disponível. Isso permite ler o lote
  mesmo depois de o Bronze2Silver retirar a chave da listagem de lotes atuais. A retenção de
  versões precisa cobrir a janela de entrega e retentativas da Lambda.

#### Quando os lotes medidos já têm uma notificação direta para outra Lambda

O S3 rejeita notificações sobrepostas para os mesmos objetos e tipos de evento. Nesse caso,
habilite a entrega do S3 ao EventBridge e encaminhe os lotes medidos à Silver2Gold por uma
regra no barramento padrão. Use `source = aws.s3`, `detail-type = Object Created`,
`detail.bucket.name = noctua-s3` e dez alternativas `wildcard` para `detail.object.key`,
de `*/02-silver/*/*0.csv` a `*/02-silver/*/*9.csv`. O handler ainda valida o nome do lote.
A regra precisa de permissão para invocar a Silver2Gold como `events.amazonaws.com`.
[Eventos do S3 no EventBridge](https://docs.aws.amazon.com/AmazonS3/latest/userguide/ev-events.html)

No destino da regra, encaminhe o evento completo. A Lambda lê `detail.bucket.name`,
`detail.object.key` e, quando houver, `detail.object.version-id`. Regras existentes
que encapsulam o evento em `Records` com `eventSource: aws.s3` também funcionam.

### Verificação na AWS

Publique o JAR `silver2gold-1.0-SNAPSHOT-jar-with-dependencies.jar` com Java 21 e o handler
`com.noctua.conection.lambda.EntradaLambda::handleRequest`. Após a chegada de um novo lote
datado na Silver, procure `Lote de métricas recebido para alertas` no log da Silver2Gold e
confira `{empresa}/03-gold/alertas.json` no bucket.

- Se a mensagem de recebimento estiver ausente, confira se a notificação do S3 ou a regra do
  EventBridge entrega à Silver2Gold a chave do CSV datado. Os eventos do histórico e dos
  processos têm chaves diferentes.
- Se aparecer `Erro ao processar alertas`, consulte a causa no mesmo log. Um erro de acesso
  ao consolidado pode indicar que falta à role alguma das permissões de leitura, gravação ou
  listagem descritas acima.

### Validação local

Execute `mvn -f silver2gold/pom.xml clean package` com Java 21. Os testes de alertas usam H2
em modo MySQL e um cliente S3 em memória com escritas condicionais. Eles verificam o contrato do
JSON, os limites, o reprocessamento, o isolamento entre empresas e os conflitos de ETag.
