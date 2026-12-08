package fi.hel.integration.ya.maksuliikenne.Tasmaytysraportti;

import java.util.ArrayList;
import java.util.List;

import org.apache.camel.Exchange;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.processor.aggregate.GroupedBodyAggregationStrategy;

import fi.hel.integration.ya.RedisProcessor;
import fi.hel.integration.ya.SftpProcessor;
import io.sentry.Sentry;
import io.sentry.SentryLevel;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

@ApplicationScoped
public class TasmaytysraporttiRouteBuilder extends RouteBuilder {

    @Inject
    TasmaytysraporttiCombineProcessor tasmaytysraporttiCombineProcessor;

    @Inject
    SftpProcessor sftpProcessor;

    @Inject
    RedisProcessor redisProcessor;

    private final String YATE_FILE_PREFIX = "YATE_tasmaytysraportti_";
    private final String VERKKOLEVY_LOCK_KEY = "tasmaytysraportti-verkkolevy-lock";

    @Override
    public void configure() throws Exception {

        onException(Exception.class)
            .log("Error processing täsmäytysraportti: ${exception.message}")
            .handled(true)
            .to("file:outbox/errors?fileName=tasmaytysraportti-error-${date:now:yyyyMMdd-HHmmss}.txt");

        // Timer route that triggers once at startup
        from("timer:tasmaytysraportti-starter?repeatCount=1")
            .routeId("tasmaytysraportti-starter")
            .autoStartup("{{TASMAYTYSRAPORTTI_AUTOSTARTUP}}")
            .log("Starting täsmäytysraportti processing at application startup")
            .to("direct:process-tasmaytysraportti");

        // Main processing route that reads all JSON files and creates combined CSV
        from("direct:process-tasmaytysraportti")
            .routeId("process-tasmaytysraportti")
            .log("Processing all täsmäytysraportti JSON files from verkkolevy")
            .setHeader("hostname").simple("{{VERKKOLEVY_SFTP_HOST}}")
            .setHeader("username").simple("{{VERKKOLEVY_SFTP_USER}}")
            .setHeader("password").simple("{{VERKKOLEVY_SFTP_PASSWORD}}")
            .setHeader("directoryPath", constant("/tasmaytysraportit"))
            .setHeader("filePrefix", constant("YATE_tasmaytysraportti_p24-02012566_"))
            .setHeader("reportStartDate", constant("20261101"))
            .setHeader("reportEndDate", constant("20261130"))
            .process(tasmaytysraporttiCombineProcessor)
            .choice()
                .when(simple("${body} != null && ${body} != ''"))
                    .process(exchange -> {
                        String body = exchange.getIn().getBody(String.class);
                        // Prepend a UTF-8 Byte Order Mark (BOM) to the body.
                        // This ensures that programs like Excel correctly interpret the file as UTF-8 encoded,
                        // avoiding issues with special characters (e.g., ä, ö, ü) being displayed incorrectly.
                        exchange.getIn().setBody("﻿" + body);
                    })
                    //.to("file:outbox/täsmäytysraportit?fileName=${header.CamelFileName}")
                    .log("Combined CSV: ${header.CamelFileName}")
                    // TEMPORARY: the csv is only logged for testing, restore sending to verkkolevy after testing
                    //.to("direct:tasmaytysraportti-out-verkkolevy")
                    .log("Täsmäytysraportti csv ::\n${body}")
                .otherwise()
                    .log("No data to process - no JSON files found or no records with allowed claim types")
            .endChoice();

        from("direct:tasmaytysraportti-out-verkkolevy")
            .log("send csv via sftp to logs")
            //.to("file:outbox/logs")
            .to("sftp:{{VERKKOLEVY_SFTP_HOST}}:22/logs?username={{VERKKOLEVY_SFTP_USER}}"
                + "&password={{VERKKOLEVY_SFTP_PASSWORD}}"
                + "&throwExceptionOnConnectFailed=true"
                + "&strictHostKeyChecking=no"
                + "&serverHostKeys=ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ed25519"
                + "&keyExchangeProtocols=ecdh-sha2-nistp384,ecdh-sha2-nistp256,diffie-hellman-group14-sha256,diffie-hellman-group16-sha512,diffie-hellman-group-exchange-sha256"
                + "&maximumReconnectAttempts=5"
                + "&reconnectDelay=5000")
            .log("Verkkolevy SFTP response :: ${header.CamelFtpReplyCode}  ::  ${header.CamelFtpReplyString}")
        ;

        // Scheduled transfer of täsmäytysraportti (YATE) json files from KIPA P24 to verkkolevy.
        // All YATE json files found in KIPA are copied to verkkolevy dir tasmaytysraportit,
        // after which the successfully copied files are moved to out/processed in KIPA.
        from("{{TASMAYTYSRAPORTTI_VERKKOLEVY_QUARTZ_TIMER}}")
            .routeId("tasmaytysraportti-verkkolevy")
            .autoStartup("{{TASMAYTYSRAPORTTI_VERKKOLEVY_AUTOSTARTUP}}")
            .process(exchange -> {
                boolean lockAcquired = redisProcessor.acquireLock(VERKKOLEVY_LOCK_KEY, 300);
                exchange.getIn().setHeader("lockAcquired", lockAcquired);
                log.info("Täsmäytysraportti verkkolevy lock acquired: {}", lockAcquired);
            })
            .filter(header("lockAcquired").isEqualTo(true))
                .to("direct:tasmaytysraportti-to-verkkolevy")
            .end()
        ;

        from("direct:tasmaytysraportti-to-verkkolevy")
            .routeId("tasmaytysraportti-to-verkkolevy")
            .log("Start transferring täsmäytysraportit from kipa to verkkolevy")
            .setHeader("hostname").simple("{{KIPA_SFTP_HOST}}")
            .setHeader("username").simple("{{KIPA_SFTP_USER_P24}}")
            .setHeader("password").simple("{{KIPA_SFTP_PASSWORD_P24}}")
            .setHeader("directoryPath").simple("{{KIPA_DIRECTORY_PATH_P24}}")
            .setHeader("filePrefix", constant(YATE_FILE_PREFIX))
            .bean(sftpProcessor, "getAllSFTPFileNames(*)")
            // KIPA also has YATE_tasmaytysraportti pdf files, only json files are transferred
            .process(exchange -> {
                List<String> fileNames = exchange.getIn().getBody(List.class);
                List<String> jsonFiles = new ArrayList<>();
                for (String fileName : fileNames) {
                    if (fileName.toLowerCase().endsWith(".json")) {
                        jsonFiles.add(fileName);
                    }
                }
                exchange.getIn().setBody(jsonFiles);
            })
            .choice()
                .when(simple("${body.size()} == 0"))
                    .log("No täsmäytysraportti json files found in kipa")
                .otherwise()
                    .log("Täsmäytysraportit to be transferred (${body.size()}) :: ${body}")
                    .setVariable("yateFileNames").body()
                    // Fetch all files using a single SFTP connection
                    .bean(sftpProcessor, "fetchAllFilesFromSftpWithFileNames")
                    .split(body(), new GroupedBodyAggregationStrategy())
                        .setHeader(Exchange.FILE_NAME).simple("${body[fileName]}")
                        .setBody().simple("${body[content]}")
                        // The sftp endpoint is called directly inside doTry (not via a direct route with
                        // its own onException), so that a failed copy is always caught here
                        .doTry()
                            .to("sftp:{{VERKKOLEVY_SFTP_HOST}}:22/tasmaytysraportit?username={{VERKKOLEVY_SFTP_USER}}"
                                + "&password={{VERKKOLEVY_SFTP_PASSWORD}}"
                                + "&throwExceptionOnConnectFailed=true"
                                + "&strictHostKeyChecking=no"
                                + "&serverHostKeys=ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ed25519"
                                + "&keyExchangeProtocols=ecdh-sha2-nistp384,ecdh-sha2-nistp256,diffie-hellman-group14-sha256,diffie-hellman-group16-sha512,diffie-hellman-group-exchange-sha256"
                                + "&maximumReconnectAttempts=5"
                                + "&reconnectDelay=5000")
                            .log("Copied to verkkolevy :: ${header.CamelFileName}")
                            // The file name is collected to the list of files to be moved to processed dir
                            .setBody(header(Exchange.FILE_NAME))
                        .doCatch(Exception.class)
                            .log("Failed to copy ${header.CamelFileName} to verkkolevy: ${exception.message}")
                            .process(exchange -> {
                                Exception cause = exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Exception.class);
                                String fileName = exchange.getIn().getHeader(Exchange.FILE_NAME, String.class);
                                Sentry.withScope(scope -> {
                                    scope.setLevel(SentryLevel.ERROR);
                                    scope.setTag("error.type", "tasmaytysraporttiVerkkolevyError");
                                    scope.setTag("context.fileName", fileName);
                                    Sentry.captureException(cause);
                                });
                                Sentry.flush(2000);
                            })
                            // Failed files are not moved to processed dir
                            .process(exchange -> exchange.getIn().setBody(null))
                        .end()
                    .end()
                    // Only the successfully copied files are moved to processed dir in kipa
                    .process(exchange -> {
                        List<Object> results = exchange.getIn().getBody(List.class);
                        List<String> copiedFiles = new ArrayList<>();
                        if (results != null) {
                            for (Object result : results) {
                                if (result != null) {
                                    copiedFiles.add(result.toString());
                                }
                            }
                        }
                        exchange.getIn().setBody(copiedFiles);
                    })
                    .log("Täsmäytysraportit copied to verkkolevy: ${body.size()} / ${variable.yateFileNames.size()}")
                    .choice()
                        .when(simple("${body.size()} > 0"))
                            .setHeader("targetDirectory").simple("out/processed")
                            .log("Moving täsmäytysraportit to processed dir in kipa :: ${body}")
                            .bean(sftpProcessor, "moveFilesByFileNames")
                    .end()
            .end()
        ;
    }
}
