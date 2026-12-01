package com.noctua.processamento.alertas;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.noctua.infraestrutura.banco.ConsultasAlertas;
import com.noctua.infraestrutura.banco.ConsultasAlertas.ParametroAlerta;
import com.noctua.infraestrutura.banco.DBConnectionProvider;
import com.noctua.infraestrutura.s3.S3Provider;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class Alertas {
    private static final int MAX_TENTATIVAS = 5;
    private static final ZoneId FUSO = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter DATA_CSV = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);

    public void executar(String bucket, String chave, String versao) throws Exception {
        DBConnectionProvider conexao = new DBConnectionProvider();
        try (S3Client s3 = new S3Provider().getS3Client()) {
            executar(s3, new ConsultasAlertas(conexao.getJdbcTemplate()), bucket, chave, versao);
        } finally {
            conexao.fechar();
        }
    }

    void executar(S3Client s3, ConsultasAlertas consultas, String bucket, String chave, String versao)
            throws IOException {
        String[] partes = chave.split("/");
        String empresa = partes[0];
        String hostname = partes[2];
        List<ParametroAlerta> parametros = consultas.buscar(empresa, hostname);
        if (parametros.isEmpty()) {
            throw new IOException("Mainframe sem cadastro na empresa: " + empresa + "/" + hostname);
        }

        JsonArray novos;
        GetObjectRequest.Builder pedido = GetObjectRequest.builder().bucket(bucket).key(chave);
        if (versao != null && !versao.isBlank()) {
            pedido.versionId(versao);
        }
        try (BufferedReader csv = new BufferedReader(new InputStreamReader(s3.getObject(pedido.build()), StandardCharsets.UTF_8))) {
            novos = gerar(csv, chave, hostname, parametros);
        }
        publicar(s3, bucket, empresa + "/03-gold/alertas.json", novos);
    }

    private JsonArray gerar(BufferedReader csv, String chave, String hostname,
                            List<ParametroAlerta> parametros) throws IOException {
        String cabecalho = csv.readLine();
        if (cabecalho == null) {
            throw new IOException("CSV de métricas sem cabeçalho.");
        }

        List<String> colunas = List.of(cabecalho.replace("\uFEFF", "").split(",", -1));
        int colunaHost = colunas.indexOf("HostName");
        int colunaData = colunas.indexOf("Timestamp");
        if (colunaHost < 0 || colunaData < 0) {
            throw new IOException("CSV sem HostName ou Timestamp.");
        }

        JsonArray alertas = new JsonArray();
        int numeroLinha = 1;
        String linha;
        while ((linha = csv.readLine()) != null) {
            numeroLinha++;
            if (linha.isBlank()) {
                continue;
            }

            String[] campos = linha.split(",", -1);
            if (colunaHost >= campos.length || !hostname.equals(campos[colunaHost].trim())) {
                throw new IOException("Hostname divergente na linha " + numeroLinha);
            }
            if (colunaData >= campos.length) {
                throw new IOException("Timestamp ausente na linha " + numeroLinha);
            }
            String horario = horarioCaptura(campos[colunaData], numeroLinha);

            for (ParametroAlerta parametro : parametros) {
                if (parametro.minimo() == null && parametro.maximo() == null) {
                    continue;
                }
                int coluna = colunaMetrica(colunas, parametro.componente());
                if (coluna < 0 || coluna >= campos.length || campos[coluna].isBlank()) {
                    continue;
                }

                BigDecimal valor;
                try {
                    valor = new BigDecimal(campos[coluna].trim());
                } catch (NumberFormatException erro) {
                    throw new IOException("Percentual de " + parametro.componente() + " inválido na linha " + numeroLinha, erro);
                }
                String prioridade = classificar(valor, parametro.minimo(), parametro.maximo());
                if (prioridade != null) {
                    String idAlerta = parametro.idEmpresa() + "/" + parametro.idMainframe() + "/" + chave + "#"
                            + parametro.idComponente() + "-" + parametro.componente() + "-" + numeroLinha;
                    alertas.add(criarAlerta(idAlerta, hostname, parametro, valor, horario, prioridade));
                }
            }
        }
        return alertas;
    }

    private String horarioCaptura(String texto, int numeroLinha) throws IOException {
        try {
            LocalDateTime captura = LocalDateTime.parse(texto.trim(), DATA_CSV);
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(captura.atZone(FUSO));
        } catch (DateTimeParseException erro) {
            throw new IOException("Timestamp inválido na linha " + numeroLinha, erro);
        }
    }

    private JsonObject criarAlerta(String idAlerta, String hostname, ParametroAlerta parametro,
                                   BigDecimal valor, String horario, String prioridade) {
        JsonObject alerta = new JsonObject();
        alerta.addProperty("id_alerta", idAlerta);
        alerta.addProperty("id", parametro.idMainframe());
        alerta.addProperty("hostname", hostname);
        alerta.addProperty("componente", parametro.componente());
        alerta.addProperty("valor", valor);
        alerta.addProperty("limite_min", parametro.minimo());
        alerta.addProperty("limite_max", parametro.maximo());
        alerta.addProperty("data_hora", horario);
        alerta.addProperty("empresa", parametro.empresa());
        alerta.addProperty("prioridade", prioridade);
        return alerta;
    }

    private int colunaMetrica(List<String> colunas, String componente) {
        return switch (componente) {
            case "CPU" -> colunas.indexOf("Porcentagem_CPU");
            case "RAM" -> colunas.indexOf("Porcentagem_RAM");
            case "DISCO" -> colunas.indexOf("Porcentagem_Disco");
            case "SWAP" -> colunas.indexOf("Swap");
            default -> -1;
        };
    }

    private String classificar(BigDecimal valor, BigDecimal minimo, BigDecimal maximo) {
        BigDecimal desvio;
        if (minimo != null && valor.compareTo(minimo) < 0) {
            desvio = minimo.subtract(valor);
        } else if (maximo != null && valor.compareTo(maximo) > 0) {
            desvio = valor.subtract(maximo);
        } else {
            return null;
        }

        if (desvio.compareTo(BigDecimal.TEN) >= 0) {
            return "CRITICA";
        }
        if (desvio.compareTo(BigDecimal.valueOf(5)) >= 0) {
            return "ALTA";
        }
        return "MODERADA";
    }

    private void publicar(S3Client s3, String bucket, String destino, JsonArray novos) throws IOException {
        GetObjectRequest leitura = GetObjectRequest.builder().bucket(bucket).key(destino).build();
        for (int tentativa = 0; tentativa < MAX_TENTATIVAS; tentativa++) {
            String etag = null;
            JsonArray consolidado = new JsonArray();
            try (var objeto = s3.getObject(leitura);
                 var entrada = new InputStreamReader(objeto, StandardCharsets.UTF_8)) {
                etag = objeto.response().eTag();
                if (etag == null || etag.isBlank()) {
                    throw new IOException("Consolidado sem ETag: " + destino);
                }
                consolidado = JsonParser.parseReader(entrada).getAsJsonObject().getAsJsonArray("alertas");
                if (consolidado == null) {
                    throw new IOException("Consolidado sem array de alertas: " + destino);
                }
            } catch (S3Exception erro) {
                if (erro.statusCode() != 404) {
                    throw erro;
                }
            }

            List<String> idsExistentes = new ArrayList<>();
            for (JsonElement alerta : consolidado) {
                JsonElement id = alerta.getAsJsonObject().get("id_alerta");
                if (id != null && !id.isJsonNull()) {
                    idsExistentes.add(id.getAsString());
                }
            }
            // Ordena apenas os IDs para fazer busca binária sem mudar a ordem dos alertas no JSON.
            Collections.sort(idsExistentes);
            List<String> idsAdicionados = new ArrayList<>();
            int quantidadeAnterior = consolidado.size();
            for (JsonElement alerta : novos) {
                String id = alerta.getAsJsonObject().get("id_alerta").getAsString();
                if (Collections.binarySearch(idsExistentes, id) < 0 && !idsAdicionados.contains(id)) {
                    consolidado.add(alerta);
                    idsAdicionados.add(id);
                }
            }
            if (etag != null && consolidado.size() == quantidadeAnterior) {
                return;
            }

            AwsRequestOverrideConfiguration.Builder condicao = AwsRequestOverrideConfiguration.builder();
            if (etag == null) {
                condicao.putHeader("If-None-Match", "*");
            } else {
                condicao.putHeader("If-Match", etag);
            }
            PutObjectRequest pedido = PutObjectRequest.builder().bucket(bucket).key(destino)
                    .contentType("application/json; charset=utf-8")
                    .overrideConfiguration(condicao.build()).build();

            JsonObject documento = new JsonObject();
            documento.add("alertas", consolidado);
            try {
                s3.putObject(pedido, RequestBody.fromString(documento.toString()));
                return;
            } catch (S3Exception erro) {
                if (erro.statusCode() != 409 && erro.statusCode() != 412) {
                    throw erro;
                }
            }
        }
        throw new IOException("Conflito ao atualizar os alertas: " + destino);
    }
}
