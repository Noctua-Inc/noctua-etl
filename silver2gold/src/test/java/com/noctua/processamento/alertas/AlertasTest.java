package com.noctua.processamento.alertas;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.noctua.infraestrutura.banco.ConsultasAlertas;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AlertasTest {
    private static final String BUCKET = "noctua-teste";
    private static final String EMPRESA = "são_paulo_tech_school";
    private static final String OUTRA_EMPRESA = "outra_empresa";
    private final S3Local s3 = new S3Local();
    private JdbcTemplate jdbc;
    private ConsultasAlertas consultas;

    @BeforeEach
    void prepararBanco() {
        var fonte = new JdbcDataSource();
        fonte.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(fonte);
        jdbc.execute("SET COLLATION PORTUGUESE STRENGTH PRIMARY");
        jdbc.execute("CREATE TABLE empresa (id_empresa INT PRIMARY KEY, razao_social VARCHAR(100))");
        jdbc.execute("CREATE TABLE mainframe (id_mainframe INT PRIMARY KEY, hostname VARCHAR(100), fk_empresa INT)");
        jdbc.execute("CREATE TABLE componente (id_componente INT PRIMARY KEY, tipo VARCHAR(20))");
        jdbc.execute("""
                CREATE TABLE parametro (id_mainframe INT, id_componente INT,
                    cpu_pct_min DECIMAL(5,2), cpu_pct_max DECIMAL(5,2),
                    ram_pct_min DECIMAL(5,2), ram_pct_max DECIMAL(5,2),
                    disco_pct_min DECIMAL(5,2), disco_pct_max DECIMAL(5,2),
                    swap_pct_min DECIMAL(5,2), swap_pct_max DECIMAL(5,2))
                """);
        jdbc.update("INSERT INTO empresa VALUES (1, 'São Paulo Tech School'), (2, 'Outra Empresa')");
        jdbc.update("INSERT INTO mainframe VALUES (1, 'Naleto', 1), (2, 'host_com_underline', 1), (3, 'remoto', 2), (4, 'sem_limites', 2)");
        jdbc.update("INSERT INTO componente VALUES (1, 'CPU'), (2, 'RAM'), (3, 'DISCO'), (4, 'SWAP')");
        jdbc.update("INSERT INTO parametro (id_mainframe, id_componente, ram_pct_min, ram_pct_max) VALUES (1, 2, 20.10, 80.10)");
        jdbc.update("INSERT INTO parametro (id_mainframe, id_componente, cpu_pct_min, cpu_pct_max) VALUES (2, 1, 10, 90), (3, 1, 0, 99)");
        jdbc.update("INSERT INTO parametro (id_mainframe, id_componente, swap_pct_max) VALUES (1, 4, 90)");
        jdbc.update("INSERT INTO parametro (id_mainframe, id_componente, disco_pct_min) VALUES (2, 3, 5)");
        consultas = new ConsultasAlertas(jdbc);
    }

    @Test
    void avaliaCadaCapturaComLimitesDoBancoEUsaContratoJson() throws IOException {
        String chave = lote(EMPRESA, "Naleto", """
                Naleto,2026-11-19 10:45:01,99,82.70,99,1
                Naleto,2026-11-19 10:45:04,99,85.10,99,1
                Naleto,2026-11-19 10:45:08,99,90.10,99,1
                Naleto,2026-11-19 10:45:12,99,19.10,99,1
                Naleto,2026-11-19 10:45:16,99,15.10,99,1
                Naleto,2026-11-19 10:45:20,99,10.10,99,1
                Naleto,2026-11-19 10:45:24,99,20.10,99,90
                Naleto,2026-11-19 10:45:28,99,80.10,99,90
                Naleto,2026-11-19 10:45:32,99,55.00,99,96
                """);
        executar(chave, "versao-silver");

        JsonArray alertas = s3.alertas(EMPRESA);
        assertEquals(7, alertas.size());
        String[] prioridades = {"MODERADA", "ALTA", "CRITICA", "MODERADA", "ALTA", "CRITICA", "ALTA"};
        for (int i = 0; i < prioridades.length; i++) {
            assertEquals(prioridades[i], alertas.get(i).getAsJsonObject().get("prioridade").getAsString());
        }
        var primeiro = alertas.get(0).getAsJsonObject();
        List<String> campos = List.of("id_alerta", "id", "hostname", "componente", "valor", "limite_min",
                "limite_max", "data_hora", "empresa", "prioridade");
        assertEquals(campos.size(), primeiro.size());
        for (String campo : campos) {
            assertTrue(primeiro.has(campo));
        }
        assertEquals("1/1/" + chave + "#2-RAM-2", primeiro.get("id_alerta").getAsString());
        assertEquals(1, primeiro.get("id").getAsInt());
        assertEquals("Naleto", primeiro.get("hostname").getAsString());
        assertEquals("RAM", primeiro.get("componente").getAsString());
        assertEquals(82.7, primeiro.get("valor").getAsDouble());
        assertEquals(20.1, primeiro.get("limite_min").getAsDouble());
        assertEquals(80.1, primeiro.get("limite_max").getAsDouble());
        assertEquals("São Paulo Tech School", primeiro.get("empresa").getAsString());
        assertEquals("2026-11-19T10:45:01-03:00", primeiro.get("data_hora").getAsString());
        var swap = alertas.get(6).getAsJsonObject();
        assertEquals("SWAP", swap.get("componente").getAsString());
        assertTrue(swap.get("limite_min").isJsonNull());
        assertEquals("versao-silver", s3.versaoLida);
    }

    @Test
    void criaConsolidadoVazioEAcrescentaMainframesSemDuplicarOuMisturarEmpresas() throws IOException {
        String remoto = lote(OUTRA_EMPRESA, "sem_limites", "sem_limites,2026-11-19 10:45:00,99,99,99,99");
        executar(remoto, null);
        assertEquals(0, s3.alertas(OUTRA_EMPRESA).size());
        String remoto2 = lote(OUTRA_EMPRESA, "remoto", "remoto,2026-11-19 10:45:00,100,99,99,99");
        executar(remoto2, null);

        String naleto = lote(EMPRESA, "Naleto", "Naleto,2026-11-19 10:45:00,99,92.6,99,0");
        executar(naleto, null);
        String outroHost = lote(EMPRESA, "host_com_underline", "host_com_underline,2026-11-19 10:45:00,99,99,4,99");
        executar(outroHost, null);
        executar(naleto, null);
        executar(outroHost, null);

        JsonArray alertas = s3.alertas(EMPRESA);
        assertEquals(3, alertas.size());
        assertEquals("1/1/" + naleto + "#2-RAM-2", alertas.get(0).getAsJsonObject().get("id_alerta").getAsString());
        assertEquals("1/2/" + outroHost + "#1-CPU-2", alertas.get(1).getAsJsonObject().get("id_alerta").getAsString());
        assertEquals("1/2/" + outroHost + "#3-DISCO-2", alertas.get(2).getAsJsonObject().get("id_alerta").getAsString());
        JsonArray alertasRemotos = s3.alertas(OUTRA_EMPRESA);
        assertEquals(1, alertasRemotos.size());
        assertEquals("2/3/" + remoto2 + "#1-CPU-2", alertasRemotos.get(0).getAsJsonObject().get("id_alerta").getAsString());
        assertThrows(IOException.class, () -> executar(outroHost.replace(EMPRESA, OUTRA_EMPRESA), null));
        var erro = assertThrows(IOException.class, () -> executar(naleto.replace(EMPRESA, "sao_paulo_tech_school"), null));
        assertTrue(erro.getMessage().contains("Mainframe sem cadastro"));
        assertEquals(4, s3.gravacoes.get());
    }

    @Test
    void preservaAlertasLegadosSemIdAoPublicarEReprocessar() throws IOException {
        String legado = """
                {"alertas":[{"id":"2","hostname":"host_com_underline","componente":"CPU","valor":99,
                "limite_min":10,"limite_max":90,"data_hora":"2026-11-19T10:44:00-03:00",
                "empresa":"São Paulo Tech School","prioridade":"ALTA"}]}
                """;
        s3.armazenar(EMPRESA + "/03-gold/alertas.json", new Objeto(legado, "\"legado\""));
        String chave = lote(EMPRESA, "Naleto", "Naleto,2026-11-19 10:45:00,99,92.6,99,0");

        executar(chave, null);
        executar(chave, null);

        JsonArray alertas = s3.alertas(EMPRESA);
        assertEquals(2, alertas.size());
        assertEquals(JsonParser.parseString(legado).getAsJsonObject().getAsJsonArray("alertas").get(0), alertas.get(0));
        assertEquals(1, s3.gravacoes.get());
    }

    @Test
    void rejeitaPrefixoCompartilhadoPorDuasEmpresas() {
        jdbc.update("INSERT INTO empresa VALUES (3, 'São_Paulo Tech School')");
        String chave = lote(EMPRESA, "Naleto", "Naleto,2026-11-19 10:45:00,99,92.6,99,0");

        var erro = assertThrows(IllegalStateException.class, () -> executar(chave, null));
        assertTrue(erro.getMessage().contains("Prefixo de empresa ambíguo"));
        assertEquals(0, s3.gravacoes.get());
    }

    @Test
    void relêConsolidadoDepoisDeConflitosNaCriaçãoENaAtualização() throws Exception {
        String naleto = lote(EMPRESA, "Naleto", "Naleto,2026-11-19 10:45:00,99,92.6,99,0");
        String outroHost = lote(EMPRESA, "host_com_underline", "host_com_underline,2026-11-19 10:45:00,99,99,99,99");
        s3.sincronizarLeituras(412);
        executarEmParalelo(naleto, outroHost);
        assertEquals(2, s3.alertas(EMPRESA).size());

        String naleto2 = novoLote(naleto);
        String outroHost2 = novoLote(outroHost);
        s3.sincronizarLeituras(409);
        executarEmParalelo(naleto2, outroHost2);
        assertEquals(4, s3.alertas(EMPRESA).size());
        assertEquals(2, s3.conflitos.get());
    }

    private void executarEmParalelo(String chave1, String chave2) throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var primeiro = executor.submit(() -> { executar(chave1, null); return null; });
            var segundo = executor.submit(() -> { executar(chave2, null); return null; });
            primeiro.get(10, TimeUnit.SECONDS);
            segundo.get(10, TimeUnit.SECONDS);
        }
    }

    private void executar(String chave, String versao) throws IOException {
        new Alertas().executar(s3.cliente, consultas, BUCKET, chave, versao);
    }

    private String lote(String empresa, String hostname, String linhas) {
        String chave = empresa + "/02-silver/" + hostname + "/" + hostname + "_2026-11-19_10-45.csv";
        s3.armazenar(chave, new Objeto("HostName,Timestamp,Porcentagem_CPU,Porcentagem_RAM,Porcentagem_Disco,Swap\n" + linhas, "\"csv\""));
        return chave;
    }

    private String novoLote(String chave) {
        String novaChave = chave.replace("10-45.csv", "10-46.csv");
        Objeto anterior = s3.buscar(chave);
        s3.armazenar(novaChave, new Objeto(anterior.conteudo().replace("10:45:", "10:46:"), "\"csv2\""));
        return novaChave;
    }

    private record Objeto(String conteudo, String etag) {}
    private record ObjetoNoS3(String chave, Objeto objeto) {}

    private static class S3Local {
        private final List<ObjetoNoS3> objetos = new ArrayList<>();
        final AtomicInteger gravacoes = new AtomicInteger();
        final AtomicInteger conflitos = new AtomicInteger();
        final AtomicInteger leiturasSincronizadas = new AtomicInteger();
        CyclicBarrier barreira;
        int codigoConflito;
        volatile String versaoLida;

        final S3Client cliente = (S3Client) Proxy.newProxyInstance(S3Client.class.getClassLoader(),
                new Class<?>[]{S3Client.class}, (proxy, metodo, args) -> {
                    return switch (metodo.getName()) {
                        case "getObject" -> ler((GetObjectRequest) args[0]);
                        case "putObject" -> gravar((PutObjectRequest) args[0], (RequestBody) args[1]);
                        default -> throw new UnsupportedOperationException(metodo.getName());
                    };
                });

        synchronized void armazenar(String chave, Objeto objeto) {
            ObjetoNoS3 item = new ObjetoNoS3(chave, objeto);
            for (int i = 0; i < objetos.size(); i++) {
                if (objetos.get(i).chave().equals(chave)) {
                    objetos.set(i, item);
                    return;
                }
            }
            objetos.add(item);
        }

        synchronized Objeto buscar(String chave) {
            for (ObjetoNoS3 item : objetos) {
                if (item.chave().equals(chave)) {
                    return item.objeto();
                }
            }
            return null;
        }

        void sincronizarLeituras(int codigoConflito) {
            this.codigoConflito = codigoConflito;
            barreira = new CyclicBarrier(2);
            leiturasSincronizadas.set(2);
        }

        private ResponseInputStream<GetObjectResponse> ler(GetObjectRequest pedido) throws Exception {
            assertEquals(BUCKET, pedido.bucket());
            Objeto objeto = buscar(pedido.key());
            if (pedido.key().endsWith("/alertas.json")) {
                if (leiturasSincronizadas.getAndDecrement() > 0) barreira.await(5, TimeUnit.SECONDS);
            } else {
                versaoLida = pedido.versionId();
            }
            if (objeto == null) throw S3Exception.builder().statusCode(404).build();
            return new ResponseInputStream<>(GetObjectResponse.builder().eTag(objeto.etag()).build(),
                    new ByteArrayInputStream(objeto.conteudo().getBytes(StandardCharsets.UTF_8)));
        }

        private synchronized PutObjectResponse gravar(PutObjectRequest pedido, RequestBody corpo) throws IOException {
            assertEquals(BUCKET, pedido.bucket());
            assertTrue(pedido.key().endsWith("/03-gold/alertas.json"));
            var configuracao = pedido.overrideConfiguration().orElseThrow();
            Objeto anterior = buscar(pedido.key());
            List<String> ifMatch = configuracao.headers().get("If-Match");
            boolean criar = List.of("*").equals(configuracao.headers().get("If-None-Match"));
            assertTrue(ifMatch != null || criar);
            boolean valido = anterior == null ? criar : List.of(anterior.etag()).equals(ifMatch);
            if (!valido) {
                conflitos.incrementAndGet();
                throw S3Exception.builder().statusCode(codigoConflito).build();
            }
            try (var entrada = corpo.contentStreamProvider().newStream()) {
                String conteudo = new String(entrada.readAllBytes(), StandardCharsets.UTF_8);
                String etag = "\"" + gravacoes.incrementAndGet() + "\"";
                armazenar(pedido.key(), new Objeto(conteudo, etag));
                return PutObjectResponse.builder().eTag(etag).build();
            }
        }

        JsonArray alertas(String empresa) {
            Objeto objeto = buscar(empresa + "/03-gold/alertas.json");
            var documento = JsonParser.parseString(objeto.conteudo()).getAsJsonObject();
            assertEquals(1, documento.size());
            assertTrue(documento.has("alertas"));
            return documento.getAsJsonArray("alertas");
        }
    }
}
