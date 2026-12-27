package com.gatar.recipedealer.llm;

import java.time.Duration;

/** Every Claude call of the server goes through this: it tells {@link CreditAlarm} how the call ended. */
public class CreditMonitoringClaudeClient implements ClaudeClient {

    private interface Call {
        Response run() throws LlmException;
    }

    private final ClaudeClient client;
    private final CreditAlarm alarm;

    public CreditMonitoringClaudeClient(ClaudeClient client, CreditAlarm alarm) {
        this.client = client;
        this.alarm = alarm;
    }

    @Override
    public Response extract(Request request) throws LlmException {
        return monitored(() -> client.extract(request));
    }

    @Override
    public Response ping(String model) throws LlmException {
        return monitored(() -> client.ping(model));
    }

    private Response monitored(Call call) throws LlmException {
        long started = System.nanoTime();
        Response response;
        try {
            response = call.run();
        } catch (LlmException e) {
            if (e.outOfCredit()) {
                alarm.failed(e);
            }
            throw e;
        }
        alarm.succeeded(Duration.ofNanos(System.nanoTime() - started));
        return response;
    }
}
