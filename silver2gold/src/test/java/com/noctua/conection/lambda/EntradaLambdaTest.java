package com.noctua.conection.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntradaLambdaTest {
    @Test
    void encaminhaEventoNativoDoEventBridgeComChaveLiteralEVersaoOpcional() throws IOException {
        String chave = "são_paulo+tech/02-silver/host/host_2026-11-19_10-45.csv";
        String evento = """
                {
                  "source": "aws.s3",
                  "detail-type": "Object Created",
                  "detail": {
                    "bucket": {"name": "noctua-teste"},
                    "object": {"key": "%s", "version-id": "versao-silver"}
                  }
                }
                """.formatted(chave);
        var versoes = new ArrayList<String>();
        var lambda = new EntradaLambda() {
            @Override
            void processarAlertas(String bucket, String caminho, String versao) {
                assertEquals("noctua-teste", bucket);
                assertEquals(chave, caminho);
                versoes.add(versao);
            }

            @Override
            void recuperarProcessos(String bucket, String caminho, Context contexto) {}
        };
        var logs = new StringBuilder();
        assertEquals("\"Concluído\"", invocar(lambda, evento, logs));
        invocar(lambda, evento.replace(", \"version-id\": \"versao-silver\"", ""), logs);
        invocar(lambda, evento.replace("Object Created", "Object Deleted"), logs);
        assertEquals(2, versoes.size());
        assertEquals("versao-silver", versoes.getFirst());
        assertNull(versoes.getLast());
        assertTrue(logs.toString().contains("Lote de métricas recebido para alertas: " + chave));
    }

    @Test
    void aceitaSomenteLotesIndividuaisDeMetricasParaAlertas() {
        String pasta = "empresa/02-silver/host_com_underline/";
        assertTrue(EntradaLambda.ehLoteMetricas(pasta + "host_com_underline_2026-11-19_10-45.csv"));
        assertFalse(EntradaLambda.ehLoteMetricas(pasta + "host_com_underline_historico.csv"));
        assertFalse(EntradaLambda.ehLoteMetricas(pasta + "host_com_underline_processos_2026-11-19_10-45_silver.csv"));
        assertFalse(EntradaLambda.ehLoteMetricas(pasta + "host_com_underline_processos_2026-11-19_10-45_quarentena.csv"));
        assertFalse(EntradaLambda.ehLoteMetricas("empresa/03-gold/alertas.json"));
        assertFalse(EntradaLambda.ehLoteMetricas("empresa/04-controle/host_com_underline/alertas/2026-11-19.json"));
        assertFalse(EntradaLambda.ehLoteMetricas("empresa/04-controle/host_com_underline/jira/medidos.json"));
    }

    @Test
    void encaminhaLoteVersionadoEContinuaAposFalhaDeAlertasSemReagirAoConsolidado() {
        String primeiro = "são_paulo+tech/02-silver/host_1/host_1_2026-11-19_10-45.csv";
        String segundo = "são_paulo+tech/02-silver/host_2/host_2_2026-11-19_10-45.csv";
        var chamadas = new ArrayList<String>();
        var logs = new StringBuilder();
        var lambda = new EntradaLambda() {
            @Override
            void processarAlertas(String bucket, String caminho, String versao) throws IOException {
                assertEquals("noctua-teste", bucket);
                assertEquals("versao", versao);
                chamadas.add("alertas " + caminho);
                if (primeiro.equals(caminho)) throw new IOException("lote temporariamente indisponível");
            }

            @Override
            void recuperarProcessos(String bucket, String caminho, Context contexto) {
                chamadas.add("processos " + caminho);
            }
        };
        var evento = "{\"Records\":[" + String.join(",", List.of(
                registro("aws:s3", primeiro.replace("ã", "%C3%A3").replace("+", "%2B")),
                registro("aws.s3", "são_paulo+tech/03-gold/alertas.json"),
                registro("aws.s3", segundo)
        )) + "]}";

        var erro = assertThrows(RuntimeException.class, () -> invocar(lambda, evento, logs));
        assertTrue(erro.getMessage().contains(primeiro));
        assertTrue(logs.toString().contains("lote temporariamente indisponível"));
        assertTrue(logs.toString().contains("Alertas processados: " + segundo));
        assertEquals(List.of("alertas " + primeiro, "processos " + primeiro,
                "alertas " + segundo, "processos " + segundo), chamadas);
    }

    private String invocar(EntradaLambda lambda, String evento, StringBuilder logs) throws IOException {
        var saida = new ByteArrayOutputStream();
        lambda.handleRequest(new ByteArrayInputStream(evento.getBytes(StandardCharsets.UTF_8)), saida, contexto(logs));
        return saida.toString(StandardCharsets.UTF_8);
    }

    private Context contexto(StringBuilder logs) {
        LambdaLogger logger = new LambdaLogger() {
            @Override
            public void log(String mensagem) {
                logs.append(mensagem);
            }

            @Override
            public void log(byte[] mensagem) {
                log(new String(mensagem, StandardCharsets.UTF_8));
            }
        };
        return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[]{Context.class},
                (proxy, metodo, args) -> {
                    if (metodo.getName().equals("getLogger")) return logger;
                    throw new UnsupportedOperationException(metodo.getName());
                });
    }

    private String registro(String origem, String chave) {
        return """
                {
                  "eventSource": "%s",
                  "eventName": "ObjectCreated:Put",
                  "s3": {
                    "bucket": {"name": "noctua-teste"},
                    "object": {"key": "%s", "versionId": "versao"}
                  }
                }
                """.formatted(origem, chave);
    }
}
