package com.mawai.wiibfeed.stream;

import com.mawai.wiibcommon.config.BinanceProperties;
import com.mawai.wiibcommon.market.ForceOrderService;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/** 全市场强平流：不在币池里的币不入库，但它的消息照样算这条流还活着 */
class ForceOrderStreamHandlerTest {

    @Test
    void 币池外的消息只记流的时刻不入库() {
        ForceOrderService service = mock(ForceOrderService.class);
        ForceOrderStreamHandler handler = new ForceOrderStreamHandler(new BinanceProperties(), service);

        handler.onMessage("{\"e\":\"forceOrder\",\"E\":1700000000000,\"o\":{\"s\":\"FOOUSDT\",\"S\":\"SELL\","
                + "\"q\":\"1\",\"p\":\"10\",\"ap\":\"10\",\"X\":\"FILLED\",\"T\":1700000000000}}");

        verify(service).touchStream(anyLong());
        verifyNoMoreInteractions(service);
    }
}
