package com.noctua.infraestrutura.banco;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

public class ConsultasAlertas {
    private final JdbcTemplate jdbc;

    public ConsultasAlertas(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ParametroAlerta> buscar(String empresa, String hostname) {
        EmpresaAlertas cadastro = buscarEmpresa(empresa);
        if (cadastro == null) {
            return List.of();
        }

        return jdbc.query("""
                SELECT m.id_mainframe, c.id_componente, UPPER(c.tipo) AS tipo,
                       CASE UPPER(c.tipo)
                           WHEN 'CPU' THEN p.cpu_pct_min
                           WHEN 'RAM' THEN p.ram_pct_min
                           WHEN 'DISCO' THEN p.disco_pct_min
                           WHEN 'SWAP' THEN p.swap_pct_min
                       END AS minimo,
                       CASE UPPER(c.tipo)
                           WHEN 'CPU' THEN p.cpu_pct_max
                           WHEN 'RAM' THEN p.ram_pct_max
                           WHEN 'DISCO' THEN p.disco_pct_max
                           WHEN 'SWAP' THEN p.swap_pct_max
                       END AS maximo
                FROM mainframe m
                LEFT JOIN parametro p ON p.id_mainframe = m.id_mainframe
                LEFT JOIN componente c ON c.id_componente = p.id_componente
                    AND UPPER(c.tipo) IN ('CPU', 'RAM', 'DISCO', 'SWAP')
                WHERE m.fk_empresa = ? AND m.hostname = ?
                ORDER BY c.id_componente
                """, (rs, linha) -> new ParametroAlerta(cadastro.id(), cadastro.razaoSocial(),
                rs.getInt("id_mainframe"), rs.getInt("id_componente"), rs.getString("tipo"),
                rs.getBigDecimal("minimo"), rs.getBigDecimal("maximo")), cadastro.id(), hostname);
    }

    private EmpresaAlertas buscarEmpresa(String empresa) {
        List<EmpresaAlertas> candidatas = jdbc.query("""
                SELECT id_empresa, razao_social FROM empresa
                WHERE REPLACE(LOWER(razao_social), ' ', '_') = ?
                """, (rs, linha) -> new EmpresaAlertas(rs.getInt("id_empresa"), rs.getString("razao_social")), empresa);
        // O prefixo do S3 distingue acentos e maiúsculas, mesmo quando a collation do MySQL não distingue.
        EmpresaAlertas cadastro = null;
        for (EmpresaAlertas candidata : candidatas) {
            String prefixo = candidata.razaoSocial().toLowerCase(Locale.ROOT).replace(' ', '_');
            if (prefixo.equals(empresa)) {
                if (cadastro != null) {
                    throw new IllegalStateException("Prefixo de empresa ambíguo no S3: " + empresa);
                }
                cadastro = candidata;
            }
        }
        return cadastro;
    }

    private record EmpresaAlertas(int id, String razaoSocial) {}

    public record ParametroAlerta(int idEmpresa, String empresa, int idMainframe, int idComponente,
                                 String componente, BigDecimal minimo, BigDecimal maximo) {}
}
