package nablarch.fw.web.httpserver;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import nablarch.core.ThreadContext;
import nablarch.core.repository.SystemRepository;
import nablarch.fw.ExecutionContext;
import nablarch.fw.Handler;
import nablarch.fw.web.HttpRequestHandler;
import nablarch.fw.web.HttpResponse;
import nablarch.fw.web.HttpServer;
import nablarch.fw.web.MockHttpRequest;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link HttpServerJetty9#handle(nablarch.fw.web.HttpRequest, ExecutionContext)} が、
 * サーバ側のリクエストの処理が終わってから戻ることのテスト。
 */
public class HttpServerJetty9RequestCompletionTest {

    /** 応答のあとの後処理にかける時間（ミリ秒） */
    private static final long POST_PROCESSING_MILLIS = 500L;

    @Before
    public void setUp() {
        SystemRepository.clear();
        ThreadContext.clear();
    }

    /**
     * 応答を書き終えたあとにハンドラの後処理が続いても、後処理が終わってから戻ること。
     * <p>
     * {@code HttpResponseHandler} が JSP へのフォワードで応答を書き終えたあと、その外側のハンドラが後処理をする。
     * 応答はそろっていても、後処理が終わるまでは戻らないことを確かめる。
     * </p>
     */
    @Test
    public void handleReturnsAfterPostProcessingOfOuterHandlerCompletes() {
        AtomicBoolean postProcessed = new AtomicBoolean(false);
        HttpServer server = startServer((HttpRequestHandler) (req, ctx) -> {
            HttpResponse res = ctx.handleNext(req);
            sleep(POST_PROCESSING_MILLIS);
            postProcessed.set(true);
            return res;
        });

        HttpResponse res = server.handle(new MockHttpRequest("GET /index HTTP/1.1"), new ExecutionContext());

        assertThat(res.getStatusCode(), is(200));
        assertTrue("handle が戻ったときには、応答のあとの後処理まで終わっている", postProcessed.get());
    }

    /**
     * サーバ側の処理が終わったら、待ち時間の上限まで待たずに戻ること。
     * <p>
     * 処理の完了を知らせる仕組みは、ハンドラキューの構成によらない。
     * テスト用のハンドラを入れていない構成でも、処理が終わればすぐに戻る。
     * </p>
     */
    @Test
    public void handleReturnsAsSoonAsProcessingCompletes() {
        HttpServer server = startServer((HttpRequestHandler) (req, ctx) -> ctx.handleNext(req));

        long start = System.nanoTime();
        HttpResponse res = server.handle(new MockHttpRequest("GET /index HTTP/1.1"), new ExecutionContext());
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(res.getStatusCode(), is(200));
        assertThat("待ち時間の上限（10 秒）まで待たずに戻る", elapsedMillis, lessThan(5000L));
    }

    /**
     * 先頭に指定のハンドラを置き、JSP へフォワードする応答を返すサーバを立ち上げる。
     *
     * @param outermost ハンドラキューの先頭（{@code HttpResponseHandler} より外側）に置くハンドラ
     * @return 立ち上げたサーバ
     */
    private static HttpServer startServer(Handler<?, ?> outermost) {
        HttpServer server = new HttpServerJetty9()
                .setWarBasePath("classpath://nablarch/fw/web/sample/app/");
        List<Handler> queue = new ArrayList<>(server.getHandlerQueue());
        queue.add(0, outermost);
        queue.add((HttpRequestHandler) (req, ctx) -> new HttpResponse(200).setContentPath("servlet:///jsp/index.jsp"));
        server.setHandlerQueue(queue);
        return server.startLocal();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
