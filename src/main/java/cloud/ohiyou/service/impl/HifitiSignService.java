package cloud.ohiyou.service.impl;

import cloud.ohiyou.constant.HifiniConstants;
import cloud.ohiyou.service.ISignService;
import cloud.ohiyou.utils.OkHttpUtils;
import cloud.ohiyou.utils.ResponseUtils;
import cloud.ohiyou.vo.SignResultVO;
import cloud.ohiyou.vo.UserInfoVO;
import com.alibaba.fastjson2.JSON;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HiFiNi 签到服务实现
 *
 * @author ohiyou
 */
public class HifitiSignService implements ISignService {

    private static final Logger logger = LoggerFactory.getLogger(HifitiSignService.class);

    private static final OkHttpClient client = OkHttpUtils.getClient();
    private final Random random = new Random();

    /**
     * 签到
     *
     * @param cookie cookie
     * @return 签到结果
     */
    @Override
    public SignResultVO signIn(String cookie) {
        try {
            String userAgent = getRandomUserAgent();

            RequestBody emptyBody = RequestBody.create("",
                    MediaType.get("application/x-www-form-urlencoded; charset=UTF-8"));

            Request request = new Request.Builder()
                    .url(HifiniConstants.SIGN_URL)
                    .post(emptyBody)
                    .addHeader("Cookie", cookie)
                    .addHeader("User-Agent", userAgent)
                    .addHeader("X-Requested-With", "XMLHttpRequest")
                    .addHeader("Referer", HifiniConstants.SIGN_URL)
                    .build();

            try (Response response = client.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    return new SignResultVO(2, "请求失败，Http状态码：" + response.code());
                }

                String responseBody = ResponseUtils.readResponse(response);
                logger.info("签到响应内容: {}", responseBody);
                return JSON.parseObject(responseBody, SignResultVO.class);
            }
        } catch (Exception e) {
            logger.error("签到异常: {}", e.getMessage(), e);
            return new SignResultVO(2, "签到异常：" + e.getMessage());
        }
    }

    /**
     * 获取随机的 User-Agent
     */
    private String getRandomUserAgent() {
        return HifiniConstants.USER_AGENTS.get(random.nextInt(HifiniConstants.USER_AGENTS.size()));
    }

    /**
     * 发送 GET 请求；hifiti.com 对首次访问（如 GitHub Actions 新 IP）会返回 403 并在响应头
     * Set-Cookie 下发校验 Cookie，带上下发的 Cookie 重试一次即可通过。
     */
    private Response executeGet(String url, String cookie, String userAgent, String referer) throws Exception {
        Request request = new Request.Builder()
                .url(url)
                .get()
                .addHeader("Cookie", cookie)
                .addHeader("User-Agent", userAgent)
                .addHeader("Referer", referer)
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .addHeader("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .build();

        Response response = client.newCall(request).execute();
        if (response.code() == 403) {
            List<String> setCookies = response.headers("Set-Cookie");
            response.close();
            if (!setCookies.isEmpty()) {
                String retryCookie = mergeCookies(cookie, setCookies);
                logger.debug("HiFiTi 首次请求返回 403，携带校验 Cookie 重试: {}", url);
                Request retryRequest = request.newBuilder()
                        .header("Cookie", retryCookie)
                        .build();
                response = client.newCall(retryRequest).execute();
            } else {
                throw new RuntimeException("HTTP 403，且响应未携带 Set-Cookie");
            }
        }
        return response;
    }

    /**
     * 合并原始 Cookie 与响应 Set-Cookie（同名覆盖）
     */
    private String mergeCookies(String originalCookie, List<String> setCookies) {
        Map<String, String> cookies = new LinkedHashMap<>();
        if (originalCookie != null) {
            for (String part : originalCookie.split(";")) {
                String trimmed = part.trim();
                int idx = trimmed.indexOf('=');
                if (idx > 0) {
                    cookies.put(trimmed.substring(0, idx), trimmed.substring(idx + 1));
                }
            }
        }
        for (String setCookie : setCookies) {
            String pair = setCookie.split(";", 2)[0].trim();
            int idx = pair.indexOf('=');
            if (idx > 0) {
                cookies.put(pair.substring(0, idx), pair.substring(idx + 1));
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : cookies.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    /**
     * 获取用户信息
     *
     * @param cookie cookie
     * @return 用户信息
     */
    @Override
    public UserInfoVO getUserInfo(String cookie) {
        try {
            String userAgent = getRandomUserAgent();

            try (Response response = executeGet(HifiniConstants.USER_INFO_URL, cookie, userAgent,
                    HifiniConstants.BASE_URL + "/")) {
                if (!response.isSuccessful()) {
                    throw new RuntimeException("获取用户信息失败，HTTP状态码: " + response.code());
                }

                String pageContent = ResponseUtils.readResponse(response);
                return parseUserInfo(pageContent);
            }

        } catch (Exception e) {
            logger.error("获取用户信息异常: {}", e.getMessage(), e);
            throw new RuntimeException("获取用户信息失败: " + e.getMessage());
        }
    }

    /**
     * 获取连续签到天数
     *
     * @param cookie 用户cookie
     * @return 连续签到天数
     */
    @Override
    public Integer getSignStreak(String cookie) {
        try {
            String userAgent = getRandomUserAgent();

            try (Response response = executeGet(HifiniConstants.SIGN_URL, cookie, userAgent,
                    HifiniConstants.BASE_URL + "/")) {
                if (!response.isSuccessful()) {
                    return null;
                }

                String pageContent = ResponseUtils.readResponse(response);
                return parseSignStreak(pageContent);
            }

        } catch (Exception e) {
            logger.error("获取连续签到天数异常: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 从my.htm页面内容解析用户信息
     */
    private UserInfoVO parseUserInfo(String pageContent) {
        UserInfoVO userInfo = new UserInfoVO();

        try {
            // 解析用户名
            Pattern namePattern = Pattern.compile(HifiniConstants.REGEX_USERNAME);
            Matcher nameMatcher = namePattern.matcher(pageContent);
            if (nameMatcher.find()) {
                userInfo.setUserName(nameMatcher.group(1).trim());
            }

            // 解析金币数量
            Pattern coinPattern = Pattern.compile(HifiniConstants.REGEX_COINS);
            Matcher coinMatcher = coinPattern.matcher(pageContent);
            if (coinMatcher.find()) {
                userInfo.setCoins(Integer.parseInt(coinMatcher.group(1)));
            }

        } catch (Exception e) {
            logger.error("解析用户信息时出错: {}", e.getMessage(), e);
        }

        return userInfo;
    }

    /**
     * 从sg_sign.htm页面解析连续签到天数
     */
    private Integer parseSignStreak(String signPageContent) {
        try {
            // 匹配 JavaScript 变量中的连续签到天数
            Pattern streakPattern = Pattern.compile(HifiniConstants.REGEX_SIGN_STREAK);
            Matcher streakMatcher = streakPattern.matcher(signPageContent);
            if (streakMatcher.find()) {
                int streak = Integer.parseInt(streakMatcher.group(1));
                logger.debug("解析连续签到天数成功: {} 天", streak);
                return streak;
            } else {
                logger.debug("页面中未找到连续签到天数信息");
                // 尝试更宽松的匹配
                Pattern fallbackPattern = Pattern.compile(HifiniConstants.REGEX_SIGN_STREAK_FALLBACK);
                Matcher fallbackMatcher = fallbackPattern.matcher(signPageContent);
                if (fallbackMatcher.find()) {
                    int streak = Integer.parseInt(fallbackMatcher.group(1));
                    logger.debug("通过备用方式解析连续签到天数成功: {} 天", streak);
                    return streak;
                }
            }
        } catch (Exception e) {
            logger.error("解析连续签到天数时出错: {}", e.getMessage(), e);
        }
        return null;
    }
}
