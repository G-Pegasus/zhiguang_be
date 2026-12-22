package com.tongji.knowpost.api;

import com.tongji.auth.config.SecurityConfig;
import com.tongji.auth.token.JwtService;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.service.KnowPostFeedService;
import com.tongji.knowpost.service.KnowPostService;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(KnowPostController.class)
@Import(SecurityConfig.class)
class FollowingFeedSecurityTest {
    private static final String PUBLIC = "/api/v1/knowposts/feed";
    private static final String FOLLOWING = PUBLIC + "/following";

    @Autowired private MockMvc mvc;
    @MockBean private KnowPostService knowPostService;
    @MockBean private KnowPostFeedService feedService;
    @MockBean private JwtDecoder decoder;
    @MockBean(answer = Answers.CALLS_REAL_METHODS) private JwtService jwtService;

    @Test
    void onlyPublicFeedAllowsAnonymousAccess() throws Exception {
        mvc.perform(get(FOLLOWING)).andExpect(status().isUnauthorized());
        verifyNoInteractions(feedService);

        when(feedService.getPublicFeed(1, 20, null)).thenReturn(new FeedPageResponse(List.of(), 1, 20, false));
        mvc.perform(get(PUBLIC)).andExpect(status().isOk());
        verify(feedService).getPublicFeed(1, 20, null);
    }

    @Test
    void bearerIdentityOverridesCallerSuppliedUserIdAndDefaultsToFirstPage() throws Exception {
        Jwt jwt = Jwt.withTokenValue("test-token").header("alg", "RS256").claim("uid", 42L).build();
        when(decoder.decode("test-token")).thenReturn(jwt);
        when(feedService.getFollowingFeed(42L, 1, 20)).thenReturn(new FeedPageResponse(List.of(), 1, 20, false));

        mvc.perform(get(FOLLOWING).header("Authorization", "Bearer test-token").param("userId", "99"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasMore").value(false));
        verify(feedService).getFollowingFeed(42L, 1, 20);
    }
}
