package com.noctua.conection.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3BucketEntity;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3Entity;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3ObjectEntity;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntradaLambdaTest {
    @Test
    void interpretaChavesDeNotificacoesDiretasETransformadas() {
        String chave = "são_paulo+tech/02-silver/host/host_2026-11-19_10-45.csv";
        String codificada = "s%C3%A3o_paulo%2Btech/02-silver/host/host_2026-11-19_10-45.csv";
        assertEquals(chave, EntradaLambda.chaveObjeto(registro("aws:s3", codificada)));
        assertEquals(chave, EntradaLambda.chaveObjeto(registro("aws.s3", chave)));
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
        String primeiro = "são_paulo/02-silver/host_1/host_1_2026-11-19_10-45.csv";
        String segundo = "são_paulo/02-silver/host_2/host_2_2026-11-19_10-45.csv";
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
        var evento = new S3Event(List.of(
                registro("aws:s3", primeiro.replace("ã", "%C3%A3")),
                registro("aws.s3", "são_paulo/03-gold/alertas.json"),
                registro("aws.s3", segundo)
        ));

        var erro = assertThrows(RuntimeException.class, () -> lambda.handleRequest(evento, contexto(logs)));
        assertTrue(erro.getMessage().contains(primeiro));
        assertTrue(logs.toString().contains("lote temporariamente indisponível"));
        assertTrue(logs.toString().contains("Alertas processados: " + segundo));
        assertEquals(List.of("alertas " + primeiro, "processos " + primeiro,
                "alertas " + segundo, "processos " + segundo), chamadas);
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

    private S3EventNotificationRecord registro(String origem, String chave) {
        var objeto = new S3ObjectEntity(chave, 42L, "etag", "versao", "sequencia");
        var s3 = new S3Entity(null, new S3BucketEntity("noctua-teste", null, null), objeto, "1.0");
        return new S3EventNotificationRecord(null, "ObjectCreated:Put", origem, "2026-11-19T13:45:00Z",
                "2.1", null, null, s3, null);
    }
}
