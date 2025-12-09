package school.sptech;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import school.sptech.client.S3Provider;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

public class Main {

    private static final Integer limiteLinhasPorExec = 2500;

    public static void main(String[] args) throws IOException {

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        ConexaoBD conexaoBD = new ConexaoBD();
        JdbcTemplate connection = conexaoBD.getConnection();
        DatabaseLogger databaseLogger = new DatabaseLogger(connection); // agregação agui
        LoggerCron loggerCron = new LoggerCron(connection);
        Integer idEmpresa = 1;

        S3Client s3Client = new S3Provider().getS3Client();
        String bucketName = "teste-bucket-sptech";
        final String keyName = "credit_card_fraud_dataset_teste.xlsx";
        String webhookResumoUrl = "";
        String webhookParamUrl = "";


        SlackLogger slackResumoLogger = new SlackLogger(connection, webhookResumoUrl, idEmpresa);
        SlackLogger slackParamLogger = new SlackLogger(connection, webhookParamUrl, idEmpresa);

        System.out.println("\n===============================================");
        System.out.println("INICIANDO PROCESSO DE SINCRONIZACAO COM O S3");
        System.out.println("===============================================\n");

        loggerCron.executarLog();

        Integer ultimaLinhaProcessada = buscarUltimaLinhaProcessada(connection, idEmpresa);
        System.out.println("última linha que foi processada " + ultimaLinhaProcessada);

        // ===== Ler o Excel diretamente do S3  =====
        List<Compra> comprasList;
        Integer novaUltimaLinhaProcessada;
        try {
            GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                    .bucket(bucketName)
                    .key(keyName)
                    .build();

            try (InputStream inputStream = s3Client.getObject(
                    getObjectRequest, ResponseTransformer.toInputStream())) {

                LeitorExcel leitorExcel = new LeitorExcel();
                LeitorExcel.ResultadoLeituraExcel resultado = leitorExcel.extrairComprasComLimite(inputStream, ultimaLinhaProcessada, limiteLinhasPorExec);

                comprasList = resultado.getCompras();
                novaUltimaLinhaProcessada = resultado.getUltimaLinhaLida();
            }

            System.out.println("\nCompras sendo extraídas na execução desse lote: " + comprasList.size());
            logBd(databaseLogger, null, "Leitura Excel", NivelSeveridade.INFO,
                    "Extraídas " + comprasList.size() + " compras do Excel");

        } catch (S3Exception e) {
            erro("Erro ao obter arquivo do S3: " + e.getMessage());
            logBd(databaseLogger, null, "Leitura Excel", NivelSeveridade.ERROR, e.getMessage());
            return;
        } catch (IOException e) {
            erro("Erro ao ler o Excel: " + e.getMessage());
            logBd(databaseLogger, null, "Leitura Excel", NivelSeveridade.ERROR, e.getMessage());
            return;
        }

        if(comprasList.isEmpty()) {
            aviso("Nenhuma compra foi encontrada nesse lote. Pode ser que tenha chegado ao fim do arquivo");
            notificarResumoFraudesAcumulado(connection, slackResumoLogger, idEmpresa);
            System.out.println("\nProcesso concluído (não tem mais novas linhas).");
            System.out.println("===============================================\n");
            return;
        }

        // ===== Inserções no banco =====
        String sqlInsert = "INSERT IGNORE INTO compra (id_compra, id_empresa, data_hora_transacao, valor_transacao, tipo_transacao, cidade, fraude) VALUES (?, ?, ?, ?, ?, ?, ?)";

        for (Compra compra : comprasList) {

            Integer transactionID = compra.getId_compra();
            LocalDateTime transactionDate = LocalDateTime.parse(
                    compra.getData_hora_transacao().substring(0, 19), formatter);
            Double amount = compra.getValor_transacao();
            Integer merchantID = compra.getId_empresa(); // se for usar depois
            String transactionType = compra.getTipo_transacao();
            String location = compra.getCidade();
            Integer isFraud = compra.getFraude();

            int linhasAfetadas = connection.update(
                    sqlInsert,
                    transactionID,
                    idEmpresa,
                    transactionDate,
                    amount,
                    transactionType,
                    location,
                    isFraud
            );

            if (linhasAfetadas > 0) {
                sucesso("Compra " + transactionID + " inserida no banco com sucesso.");
                logBd(databaseLogger, transactionID, "Inserção de compra", NivelSeveridade.INFO,
                        "Compra " + transactionID + " inserida");
            } else {
                aviso("Compra " + transactionID + " já existe no banco (INSERT IGNORE).");
                logBd(databaseLogger, transactionID, "Verificação de compra", NivelSeveridade.INFO,
                        "Compra já existente");
            }
        }


        atualizarUltimaLinhaProcessada(connection, idEmpresa, novaUltimaLinhaProcessada);
        sucesso("Atualizando a última linha processada para: " + novaUltimaLinhaProcessada);

        String sqlAlertas = "SELECT * FROM alerta_personalizado WHERE id_empresa = ? AND ativo = 1";
        List<AlertaPersonalizado> alertas = connection.query(sqlAlertas, new BeanPropertyRowMapper<>(AlertaPersonalizado.class), idEmpresa);

        // parte não está sendo utilizada pq estamos pegando os valores pelo select do notificarResumoFraudesAcumulado()
        int totalFraudesGeral = 0;
        double totalPrejuizoGeral = 0.0;

        for (Compra compra : comprasList) {
            if(compra.getFraude() != null && compra.getFraude() == 1){
                totalFraudesGeral++;
                if(compra.getValor_transacao() != null){
                    totalPrejuizoGeral += compra.getValor_transacao();
                }
            }
            for (AlertaPersonalizado alerta : alertas) {
                if(alerta.slackParams(compra, formatter)) {
                    alerta.registrarCompra(compra);
                }
            }
        }

        for (AlertaPersonalizado alerta : alertas) {
            if(alerta.getTotalFraudes() > 0) {
                slackParamLogger.notificarResumoAlerta(alerta);
            }
        }

        notificarResumoFraudesAcumulado(connection, slackResumoLogger, idEmpresa);

        System.out.println("\nProcesso concluído com sucesso!");
        System.out.println("===============================================\n");
    }

    private static Integer buscarUltimaLinhaProcessada(JdbcTemplate connection, Integer idEmpresa){
        try{
            String sql = "SELECT ultima_linha_processada from controle_importacao WHERE id_empresa = ?";
            Integer valor = connection.queryForObject(sql, Integer.class, idEmpresa);
            return valor != null ? valor : 0;
        } catch (EmptyResultDataAccessException e){
            String insert = "INSERT INTO controle_importacao (id_empresa, ultima_linha_processada) VALUES (?,?)";
            connection.update(insert, idEmpresa, 0);
            return 0;
        }
    }

    private static void atualizarUltimaLinhaProcessada(JdbcTemplate connection, Integer idEmpresa, Integer novaUltimaLinha){
        String sql = "UPDATE controle_importacao SET ultima_linha_processada = ? WHERE id_empresa = ?";
        connection.update(sql, novaUltimaLinha, idEmpresa);
    }

    private static void notificarResumoFraudesAcumulado(JdbcTemplate connection, SlackLogger slackResumoLogger, Integer idEmpresa){
        String sqlResumo = "SELECT COUNT(*) AS total_fraudes, COALESCE(SUM(valor_transacao), 0) AS total_prejuizo FROM compra WHERE id_empresa = ? AND fraude = 1";

        Map<String, Object> resumo = connection.queryForMap(sqlResumo, idEmpresa);

        Integer totalFraudes = ((Number) resumo.get("total_fraudes")).intValue();
        Double totalPrejuizo = ((Number) resumo.get("total_prejuizo")).doubleValue();

        slackResumoLogger.notificarResumoFraudes(totalFraudes, totalPrejuizo);
    }

    private static void logBd(DatabaseLogger logger, Integer idCompra, String acao, NivelSeveridade nivel, String mensagem) {
        String sql = "INSERT INTO log (id_compra_log, data_hora, acao, nivel_severidade, mensagem) VALUES (?, ?, ?, ?, ?)";
        logger.getJdbcTemplate().update(sql, idCompra, LocalDateTime.now(), acao, nivel.getCodigo(), mensagem);
    }

    private static void sucesso(String msg) {
        System.out.println("[OK] " + msg);
    }

    private static void aviso(String msg) {
        System.out.println("[INFO] " + msg);
    }

    private static void erro(String msg) {
        System.err.println("[ERRO] " + msg);
    }
}