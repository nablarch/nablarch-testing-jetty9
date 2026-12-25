package nablarch.fw.web.httpserver;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.servlet.DispatcherType;
import javax.servlet.Filter;

import org.apache.tomcat.JarScanner;
import org.apache.tomcat.util.scan.StandardJarScanner;
import org.eclipse.jetty.annotations.AnnotationConfiguration;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.RequestLog;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.session.SessionHandler;
import org.eclipse.jetty.servlet.FilterHolder;
import org.eclipse.jetty.util.resource.ResourceCollection;
import org.eclipse.jetty.webapp.Configuration;
import org.eclipse.jetty.webapp.WebAppContext;

import nablarch.core.log.Logger;
import nablarch.core.log.LoggerManager;
import nablarch.core.util.annotation.Published;
import nablarch.fw.ExecutionContext;
import nablarch.fw.web.HttpRequest;
import nablarch.fw.web.HttpResponse;
import nablarch.fw.web.HttpServer;
import nablarch.fw.web.MockHttpRequest;
import nablarch.fw.web.ResourceLocator;
import org.eclipse.jetty.webapp.WebInfConfiguration;
import org.eclipse.jetty.webapp.WebXmlConfiguration;

/**
 * Jetty9対応の{@link HttpServer}サブクラス。
 *
 * @author Taichi Uragami
 * @author Yutaka Kanayama
 */
@Published(tag = "architect")
public class HttpServerJetty9 extends HttpServer {


    /** アプリケーションサーバの実体 */
    private Server jetty;

    /** 自動テスト実行用コネクター */
    private LocalConnector localConnector;

    /** ロガー */
    private static final Logger LOGGER = LoggerManager.get(HttpServerJetty9.class);

    /** 応答とリクエストの処理の完了を待つ時間（秒） */
    private static final long TIMEOUT_SECONDS = 10L;

    /**
     * {@link #handle(HttpRequest, ExecutionContext)} で送ったリクエストの、処理の完了を待つラッチ。
     * <p>
     * キーはリクエストを送った接続。{@link LocalConnector} は送るたびに接続を作るので、接続とリクエストは 1 対 1 になる。
     * </p>
     */
    private final Map<EndPoint, CountDownLatch> requestCompletions = new ConcurrentHashMap<EndPoint, CountDownLatch>();

    /**
     * サーバを起動する。
     * <pre>
     * サーバスレッドを生成し、port()メソッドで指定されたポート番号上の
     * HTTPリクエストに対して処理を行う。
     * </pre>
     *
     * @return このオブジェクト自体
     */
    public HttpServerJetty9 start() {
        jetty = new Server(getPort());
        Connector conn = new ServerConnector(jetty);
        initialize(conn);
        try {
            jetty.start();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return this;
    }


    /**
     * このサーバをテストモードで起動する。
     * @return このオブジェクト自体
     */
    public HttpServerJetty9 startLocal() {
        jetty = new Server();
        localConnector = new LocalConnector(jetty);
        initialize(localConnector);
        // Jetty はリクエストの処理がすべて終わったとき（アプリに届かなかった場合も含む）にリクエストログを呼ぶ。
        // これを、handle で送ったリクエストの処理が終わった合図に使う。
        jetty.setRequestLog(new RequestLog() {
            @Override
            public void log(Request request, Response response) {
                CountDownLatch completion = requestCompletions.remove(request.getHttpChannel().getEndPoint());
                if (completion != null) {
                    completion.countDown();
                }
            }
        });
        try {
            jetty.start();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return this;
    }

    /**
     * サーバスレッドが終了するまでカレントスレッドをwaitさせる。
     *
     * @return このオブジェクト自体
     */
    public HttpServer join() {
        try {
            jetty.join();

        } catch (InterruptedException e) {
            // カレントスレッドに割り込み要求を行ってから抜ける。
            Thread.currentThread().interrupt();
        }
        return this;
    }

    /**
     * {@inheritDoc}
     * <pre>
     * このクラスの実装では、
     * 引数のHTTPリクエストオブジェクトをHTTPメッセージにシリアライズし、
     * ローカルコネクションに送信する。
     * 内蔵アプリケーションサーバでの処理後、返信されたHTTPレスポンスメッセージを
     * HTTPレスポンスオブジェクトにパースし、この関数の戻り値として返す。
     * また、HTTPダンプ出力が有効である場合、
     * そのレスポンスボディの内容を所定のディレクトリに出力する。
     * </pre>
     */
    public HttpResponse handle(HttpRequest req, ExecutionContext sourceContext) {
        if (localConnector == null) {
            throw new RuntimeException(
                    "this server is not running on a local connector. "
                            + "you must call startLocal() method beforehand."
            );
        }

        String host = req.getHost();
        if (host == null || host.isEmpty()) {
            ((MockHttpRequest) req).setHost("127.0.0.1");
        }

        try {
            byte[] rawReq = req.toString().getBytes();
            ByteBuffer response = sendAndWaitForCompletion(rawReq);
            byte[] rawRes = response.array();
            HttpResponse res = HttpResponse.parse(rawRes);
            if (isHttpDumpEnabled()) {
                dumpHttpMessage(req, res);
            }
            return res;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * リクエストを送り、応答を受け取ったうえで、サーバ側のリクエストの処理が終わるまで待つ。
     * <p>
     * 応答は、サーバ側の処理がすべて終わる前にそろうことがある（JSP へのフォワードで応答を書き終えたあとも、
     * 呼び出し元のハンドラの後処理が続く場合など）。テストは処理が終わったあとの状態を確かめるため、
     * 応答を受け取ったあと、Jetty がリクエストの処理の完了を知らせるまで待つ。
     * </p>
     *
     * @param rawReq HTTPリクエストメッセージ
     * @return HTTPレスポンスメッセージ
     * @throws Exception 送受信に失敗した場合、または待っている間に割り込まれた場合
     */
    private ByteBuffer sendAndWaitForCompletion(byte[] rawReq) throws Exception {
        LocalConnector.LocalEndPoint endPoint = localConnector.connect();
        CountDownLatch completion = new CountDownLatch(1);
        requestCompletions.put(endPoint, completion);
        try {
            endPoint.addInput(ByteBuffer.wrap(rawReq));
            ByteBuffer response = endPoint.waitForResponse(false, TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!completion.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOGGER.logWarn("the request processing did not complete within " + TIMEOUT_SECONDS + " seconds.");
            }
            return response;
        } finally {
            requestCompletions.remove(endPoint);
        }
    }

    /**
     * Jettyサーバインスタンスの初期化を行う。
     *
     * @param conn このサーバがacceptするコネクタ
     */
    private void initialize(Connector conn) {
        jetty.addConnector(conn);
        deploy();
    }

    /**
     * 内部サーバにWARをデプロイする。
     * <pre>
     * エントリポイントサーブレットと、
     * {@link #setWarBasePath(String)}で指定されたパス上に存在するWARをデプロイする。
     * </pre>
     */
    private void deploy() {
        WebAppContext webApp = new WebAppContext();
        SessionHandler sessionHandler = new SessionHandler();
        sessionHandler.setSessionIdPathParameterName("none");
        webApp.setSessionHandler(sessionHandler);
        webApp.setContextPath(getServletContextPath());
        webApp.setBaseResource(toResourceCollection(getWarBasePaths()));
        webApp.setClassLoader(Thread.currentThread().getContextClassLoader());
        StandardJarScanner scanner = new StandardJarScanner();
        scanner.setScanManifest(false);
        webApp.setAttribute(JarScanner.class.getName(), scanner);
        webApp.setPersistTempDirectory(true);

        webApp.addFilter(LazySessionInvalidationFilter.class, "/*",
                EnumSet.of(DispatcherType.REQUEST));
        Filter webFrontController = getWebFrontController();
        webApp.addFilter(
                new FilterHolder(webFrontController)
                , "/*"
                , EnumSet.of(DispatcherType.REQUEST)
        );
        Configuration[] configurations = {
                new WebInfConfiguration(),
                new WebXmlConfiguration(),
                new AnnotationConfiguration()
        };
        webApp.setConfigurations(configurations);

        File tmpDir = getTempDirectory();
        if (tmpDir != null) {
            webApp.setTempDirectory(tmpDir);
        }

        jetty.setHandler(webApp);
    }

    /**
     * {@link ResourceLocator}のリストを{@link ResourceCollection}に変換する。
     * @param warBasePaths 変換元のリスト
     * @return 変換後の {@link ResourceCollection}
     */
    private ResourceCollection toResourceCollection(List<ResourceLocator> warBasePaths) {
        String[] realPaths = new String[warBasePaths.size()];
        for (int i = 0; i < warBasePaths.size(); i++) {
            realPaths[i] = warBasePaths.get(i).getRealPath();
        }
        try {
            return new ResourceCollection(realPaths);
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "invalid warBasePath. " + warBasePaths, e);
        }
    }


}
