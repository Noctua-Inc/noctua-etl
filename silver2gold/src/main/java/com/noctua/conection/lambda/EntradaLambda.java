package com.noctua.conection.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.noctua.infraestrutura.banco.DBConnectionProvider;
import com.noctua.infraestrutura.s3.S3Provider;
import com.noctua.processamento.historico.LeitorCsv;
import com.noctua.processamento.previsoes.Previsoes;
import com.noctua.processamento.servidores.Monitoramento;
import com.noctua.processamento.processos.Silver2GoldProcessos;
import com.noctua.processamento.alertas.Alertas;
import com.noctua.processamento.correlacao.Correlacao;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class EntradaLambda implements RequestStreamHandler {

    @Override
    public void handleRequest(InputStream entrada, OutputStream saida, Context contexto) throws IOException {
        var evento = JsonParser.parseReader(new InputStreamReader(entrada, StandardCharsets.UTF_8)).getAsJsonObject();
        processar(objetosCriados(evento), contexto);
        saida.write("\"Concluído\"".getBytes(StandardCharsets.UTF_8));
    }

    private void processar(List<ObjetoCriado> objetos, Context contexto) {
        RuntimeException falhasAlertas = null;
        for (ObjetoCriado objeto : objetos) {
            String caminho = objeto.chave();
            String bucket = objeto.bucket();

            if (LeitorCsv.ehHistorico(caminho)) {

                try {
                    boolean recuperado = processarHistorico(bucket, caminho);

                    contexto.getLogger().log(
                            "Monitoramento, previsões e correlação publicados: " + caminho + "\n"
                    );
                    if (recuperado) contexto.getLogger().log("Gold de processos recuperado para: " + caminho + "\n");
                } catch (Exception erro) {
                    throw new RuntimeException(
                            "Erro ao gerar o Gold a partir do histórico.", erro
                    );
                }
                continue;
            }

            if (Silver2GoldProcessos.ehLoteSilver(caminho)) {

                try (S3Client s3 = new S3Provider().getS3Client()) {
                    if (new Silver2GoldProcessos().executar(s3, bucket, caminho)) {
                        contexto.getLogger().log("Gold de processos gerado: " + caminho + "\n");
                    } else {
                        contexto.getLogger().log("Lote de processos anterior ao publicado: " + caminho + "\n");
                    }
                } catch (Exception erro) {
                    throw new RuntimeException(
                            "Erro ao gerar o Gold de processos.", erro
                    );
                }
            } else if (ehLoteMetricas(caminho)) {
                contexto.getLogger().log("Lote de métricas recebido para alertas: " + caminho + "\n");
                try {
                    processarAlertas(bucket, caminho, objeto.versao());
                    contexto.getLogger().log("Alertas processados: " + caminho + "\n");
                } catch (Exception erro) {
                    String mensagem = "Erro ao processar alertas de " + caminho;
                    contexto.getLogger().log(mensagem + ": " + erro.getMessage() + "\n");
                    RuntimeException falha = new RuntimeException(mensagem, erro);
                    if (falhasAlertas == null) {
                        falhasAlertas = falha;
                    } else {
                        falhasAlertas.addSuppressed(falha);
                    }
                }
                recuperarSaidasGold(bucket, caminho, contexto);
            } else if (caminho.contains("/02-silver/") && caminho.endsWith("_quarentena.csv")) {
                contexto.getLogger().log("Lote de quarentena mantido na Silver: " + caminho + "\n");
            } else {
                contexto.getLogger().log("Objeto fora do fluxo Silver2Gold: " + caminho + "\n");
            }
        }

        if (falhasAlertas != null) {
            throw falhasAlertas;
        }
    }

    private static List<ObjetoCriado> objetosCriados(JsonObject evento) {
        if (evento.has("Records")) {
            List<ObjetoCriado> objetos = new ArrayList<>();
            for (var item : evento.getAsJsonArray("Records")) {
                JsonObject registro = item.getAsJsonObject();
                String nomeEvento = texto(registro, "eventName");
                if (nomeEvento != null && !nomeEvento.equals("ObjectCreated") && !nomeEvento.startsWith("ObjectCreated:")) {
                    continue;
                }
                boolean chaveCodificada = !"aws.s3".equals(texto(registro, "eventSource"));
                objetos.add(lerObjeto(registro.getAsJsonObject("s3"), "versionId", chaveCodificada));
            }
            return objetos;
        }
        if ("aws.s3".equals(texto(evento, "source"))) {
            if ("Object Created".equals(texto(evento, "detail-type"))) {
                ObjetoCriado objeto = lerObjeto(evento.getAsJsonObject("detail"), "version-id", false);
                if (evento.has("resources")) {
                    for (var recurso : evento.getAsJsonArray("resources")) {
                        if (recurso.getAsString().contains(":rule/noctua-alertas-gold-") && !ehLoteMetricas(objeto.chave())) {
                            return List.of();
                        }
                    }
                }
                return List.of(objeto);
            }
            return List.of();
        }
        if ("s3:TestEvent".equals(texto(evento, "Event"))) {
            return List.of();
        }
        throw new IllegalArgumentException("Evento esperado: notificação do S3 ou evento do S3 via EventBridge.");
    }

    private static ObjetoCriado lerObjeto(JsonObject dados, String campoVersao, boolean chaveCodificada) {
        String bucket = texto(dados.getAsJsonObject("bucket"), "name");
        JsonObject objeto = dados.getAsJsonObject("object");
        String chave = texto(objeto, "key");
        if (bucket == null || bucket.isBlank() || chave == null || chave.isEmpty()) {
            throw new IllegalArgumentException("Evento do S3 sem bucket ou chave do objeto.");
        }
        if (chaveCodificada) {
            chave = URLDecoder.decode(chave, StandardCharsets.UTF_8);
        }
        return new ObjetoCriado(bucket, chave, texto(objeto, campoVersao));
    }

    private static String texto(JsonObject dados, String campo) {
        var valor = dados == null ? null : dados.get(campo);
        return valor == null || valor.isJsonNull() ? null : valor.getAsString();
    }

    private record ObjetoCriado(String bucket, String chave, String versao) {}

    static boolean ehLoteMetricas(String chave) {
        String[] partes = chave.split("/", -1);
        if (partes.length != 4 || partes[0].isBlank() || !partes[1].equals("02-silver") || partes[2].isBlank()) {
            return false;
        }
        String prefixo = partes[2] + "_";
        String nomeArquivo = partes[3];
        if (!nomeArquivo.startsWith(prefixo)) {
            return false;
        }
        String dataDoLote = nomeArquivo.substring(prefixo.length());
        return dataDoLote.matches("\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}\\.csv");
    }

    void processarAlertas(String bucket, String caminho, String versao) throws Exception {
        new Alertas().executar(bucket, caminho, versao);
    }

    void recuperarSaidasGold(String bucket, String caminho, Context contexto) {
        try (S3Client s3 = new S3Provider().getS3Client()) {
            String[] partes = caminho.split("/");
            if (new Monitoramento().atualizarHistorico(s3, bucket, partes[0], partes[2])) {
                contexto.getLogger().log("Histórico de monitoramento recuperado para: " + caminho + "\n");
            }
            if (new Silver2GoldProcessos().recuperarSeAusente(s3, bucket, caminho)) {
                contexto.getLogger().log("Gold de processos recuperado para: " + caminho + "\n");
            }
        } catch (Exception erro) {
            throw new RuntimeException("Erro ao recuperar o Gold de monitoramento ou processos: " + caminho, erro);
        }
    }

    private boolean processarHistorico(String bucket, String caminho) throws Exception {
        try (S3Client s3 = new S3Provider().getS3Client()) {
            var historico = new LeitorCsv().ler(s3, bucket, caminho);
            new Monitoramento().executar(s3, bucket, historico);

            DBConnectionProvider conexao = new DBConnectionProvider();
            try {
                var jdbc = conexao.getJdbcTemplate();
                new Previsoes().executar(s3, jdbc, bucket, historico);
                new Correlacao().executar(s3, jdbc, bucket, historico);
            } finally {
                conexao.fechar();
            }
            return new Silver2GoldProcessos().recuperarSeAusente(s3, bucket, caminho);
        }
    }
}
