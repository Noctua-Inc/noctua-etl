package com.noctua.conection.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.noctua.infraestrutura.banco.DBConnectionProvider;
import com.noctua.infraestrutura.s3.S3Provider;
import com.noctua.processamento.historico.LeitorCsv;
import com.noctua.processamento.previsoes.Previsoes;
import com.noctua.processamento.servidores.Monitoramento;
import com.noctua.processamento.processos.Silver2GoldProcessos;
import com.noctua.processamento.alertas.Alertas;
import com.noctua.processamento.correlacao.Correlacao;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.services.s3.S3Client;


public class EntradaLambda implements RequestHandler<S3Event, String> {

    @Override
    public String handleRequest(S3Event evento, Context contexto) {

        RuntimeException falhasAlertas = null;
        for (S3EventNotificationRecord registro : evento.getRecords()) {
            var objeto = registro.getS3();
            String caminho = chaveObjeto(registro);
            String bucket = objeto.getBucket().getName();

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
                try {
                    processarAlertas(bucket, caminho, objeto.getObject().getVersionId());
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
                recuperarProcessos(bucket, caminho, contexto);
            } else if (caminho.contains("/02-silver/") && caminho.endsWith("_quarentena.csv")) {
                contexto.getLogger().log("Lote de quarentena mantido na Silver: " + caminho + "\n");
            }
        }

        if (falhasAlertas != null) {
            throw falhasAlertas;
        }
        return "Concluído";
    }

    static String chaveObjeto(S3EventNotificationRecord registro) {
        var objeto = registro.getS3().getObject();
        // O transformador do EventBridge repassa a chave literal. A notificação direta do S3 a codifica.
        if ("aws.s3".equals(registro.getEventSource())) {
            return objeto.getKey();
        }
        return objeto.getUrlDecodedKey();
    }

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

    void recuperarProcessos(String bucket, String caminho, Context contexto) {
        try (S3Client s3 = new S3Provider().getS3Client()) {
            if (new Silver2GoldProcessos().recuperarSeAusente(s3, bucket, caminho)) {
                contexto.getLogger().log("Gold de processos recuperado para: " + caminho + "\n");
            }
        } catch (Exception erro) {
            throw new RuntimeException("Erro ao recuperar o Gold de processos a partir da Silver: " + caminho, erro);
        }
    }

    private boolean processarHistorico(String bucket, String caminho) throws Exception {
        DBConnectionProvider conexao = new DBConnectionProvider();
        try (S3Client s3 = new S3Provider().getS3Client()) {
            return processarHistorico(s3, conexao.getJdbcTemplate(), bucket, caminho);
        } finally {
            conexao.fechar();
        }
    }

    static boolean processarHistorico(S3Client s3, JdbcTemplate jdbc, String bucket, String caminho) throws Exception {
        var historico = new LeitorCsv().ler(s3, bucket, caminho);
        new Monitoramento().executar(s3, bucket, historico);
        new Previsoes().executar(s3, jdbc, bucket, historico);
        new Correlacao().executar(s3, jdbc, bucket, historico);
        return new Silver2GoldProcessos().recuperarSeAusente(s3, bucket, caminho);
    }
}
