package io.student.rcc.test.fake;

import com.fasterxml.jackson.databind.JsonNode;
import io.student.rcc.api.AuthApi;
import io.student.rcc.api.core.CodeInterceptor;
import io.student.rcc.api.core.ThreadSafeCookieStore;
import io.student.rcc.config.Config;
import io.student.rcc.utils.OAuthUtils;
import okhttp3.JavaNetCookieJar;
import okhttp3.OkHttpClient;
import okhttp3.ResponseBody;
import okhttp3.logging.HttpLoggingInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.jackson.JacksonConverterFactory;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

public class OAuthTest {
    private AuthApi authApi;
    protected static final Config CFG = Config.getInstance();

    @BeforeEach
    void setUp() {
        ThreadSafeCookieStore.INSTANCE.removeAll();

        OkHttpClient httpClient = new OkHttpClient.Builder()
                .cookieJar(new JavaNetCookieJar(new CookieManager(ThreadSafeCookieStore.INSTANCE, CookiePolicy.ACCEPT_ALL)))
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(new HttpLoggingInterceptor().setLevel(HttpLoggingInterceptor.Level.HEADERS))
                .addInterceptor(new CodeInterceptor())
                .build();

        Retrofit retrofit = new Retrofit.Builder()
                .baseUrl(CFG.authUrl())
                .client(httpClient)
                .addConverterFactory(JacksonConverterFactory.create())
                .build();

        this.authApi = retrofit.create(AuthApi.class);
    }

    @Test
    @DisplayName("Полный OAuth2 PKCE флоу: Логин -> Авторизация -> Токен")
    void oauthTest() throws IOException {
        String codeVerifier = OAuthUtils.generateCodeVerifier();
        String codeChallenge = OAuthUtils.generateCodeChallenge(codeVerifier);

        Response<ResponseBody> initAuthResp = authApi.preRequestAuthorizeForm(
                "code", CFG.oauthClientId(), CFG.oauthScope(), CFG.oauthRedirectUri(), codeChallenge, "S256"
        ).execute();
        assertTrue(initAuthResp.code() == 302, "Ожидался редирект на /login, код: " + initAuthResp.code());

        Response<ResponseBody> loginFormResp = authApi.getLoginForm().execute();
        assertTrue(loginFormResp.isSuccessful(), "Ожидался 200 OK с формой логина, код: " + loginFormResp.code());

        String csrfToken = extractCsrfToken(loginFormResp.body().string());
        assertNotNull(csrfToken, "CSRF токен не найден в HTML");

        Response<Void> postLoginResp = authApi.login("Toto1", "12345", csrfToken).execute();
        assertTrue(postLoginResp.code() == 302 || postLoginResp.code() == 303, "Ошибка логина. Код: " + postLoginResp.code());

        Response<ResponseBody> authResponse = authApi.preRequestAuthorizeForm(
                "code", CFG.oauthClientId(), CFG.oauthScope(), CFG.oauthRedirectUri(), codeChallenge, "S256"
        ).execute();

        String locationHeader = null;
        String code = null;

        if (authResponse.code() == 302 || authResponse.code() == 303) {
            locationHeader = authResponse.headers().get("Location");
            code = extractCodeFromLocation(locationHeader);
        } else if (authResponse.isSuccessful()) {
            String state = extractStateFromConsentForm(authResponse.body().string());
            assertNotNull(state, "Не удалось распарсить state");

            Response<Void> consentSubmitResponse = authApi.submitConsent(
                    CFG.oauthClientId(), state, "profile"
            ).execute();
            assertTrue(consentSubmitResponse.code() == 302 || consentSubmitResponse.code() == 303,
                    "Ожидался редирект после согласия, код: " + consentSubmitResponse.code());
            locationHeader = consentSubmitResponse.headers().get("Location");
            code = extractCodeFromLocation(locationHeader);
        } else {
            fail("Неожиданный код ответа при авторизации: " + authResponse.code());
        }

        assertNotNull(code, "Не удалось извлечь 'code' из заголовка Location: " + locationHeader);

        Response<JsonNode> tokenResponse = authApi.token(
                code, CFG.oauthRedirectUri(), codeVerifier, "authorization_code", CFG.oauthClientId()
        ).execute();

        assertTrue(tokenResponse.isSuccessful(), "Запрос токена неуспешен. Код: " + tokenResponse.code() + ", Тело ошибки: " + tokenResponse.errorBody());
        assertNotNull(tokenResponse.body(), "Тело ответа токена не должно быть null");
        assertTrue(tokenResponse.body().has("access_token"));

        String accessToken = tokenResponse.body().get("access_token").asText();
        assertNotNull(accessToken, "Access token не должен быть null");
        assertFalse(accessToken.isEmpty(), "Access token не должен быть пустой строкой");

    }

    private String extractCodeFromLocation(String locationUrl) {
        if (locationUrl == null || locationUrl.isEmpty()) {
            return null;
        }

        Matcher m = Pattern.compile("[?&]code=([^&]+)").matcher(locationUrl);
        return m.find() ? m.group(1) : null;
    }

    private String extractCsrfToken(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"").matcher(html);
        return m.find() ? m.group(1) : null;
    }

    private String extractStateFromConsentForm(String html) {
        Matcher m = Pattern.compile("name=\"state\"\\s+value=\"([^\"]+)\"").matcher(html);
        return m.find() ? m.group(1) : null;
    }

}
