package com.tongji.knowpost.mapper;

import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.relation.mapper.RelationMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 在按 db/schema.sql 初始化的专用 MySQL 测试库运行。只向当前连接的临时表写入样例。
 * mvn -Dtest=FollowingFeedMySqlTest -Dfeed.test.mysql.url=jdbc:mysql://127.0.0.1:3306/feed_test test
 * 账号与密码使用 FEED_TEST_MYSQL_USER 和 FEED_TEST_MYSQL_PASSWORD。
 */
@EnabledIfSystemProperty(named = "feed.test.mysql.url", matches = "jdbc:mysql:.+")
class FollowingFeedMySqlTest {
    private SqlSession session;
    private KnowPostMapper posts;
    private RelationMapper relations;

    @BeforeEach
    void prepare() throws Exception {
        var dataSource = new DriverManagerDataSource(System.getProperty("feed.test.mysql.url"),
                System.getenv("FEED_TEST_MYSQL_USER"), System.getenv("FEED_TEST_MYSQL_PASSWORD"));
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        for (String file : new String[]{"mapper/KnowPostMapper.xml", "mapper/RelationMapper.xml"}) {
            try (var in = Resources.getResourceAsStream(file)) {
                new XMLMapperBuilder(in, config, file, config.getSqlFragments()).parse();
            }
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession();
        posts = session.getMapper(KnowPostMapper.class);
        relations = session.getMapper(RelationMapper.class);
        try (Statement sql = session.getConnection().createStatement()) {
            for (String table : new String[]{"users", "following", "know_posts"}) {
                sql.execute("CREATE TEMPORARY TABLE fixture_" + table + " LIKE " + table);
                sql.execute("ALTER TABLE fixture_" + table + " RENAME TO " + table);
            }
            sql.execute("INSERT INTO users (id,nickname) VALUES (2,'A'),(3,'B')");
            sql.execute("""
                    INSERT INTO know_posts (id,creator_id,status,visible,publish_time,is_top) VALUES
                    (101,2,'published','public','2026-01-01 10:00:00',1),
                    (102,2,'published','public','2026-01-02 10:00:00',0),
                    (103,2,'published','public','2026-01-02 10:00:00',0),
                    (104,2,'draft','public',NULL,0),
                    (105,2,'published','private','2026-01-03 10:00:00',0),
                    (106,2,'deleted','public','2026-01-04 10:00:00',0),
                    (201,3,'published','public','2026-01-05 10:00:00',0)
                    """);
        }
        relations.insertFollowing(1L, 1L, 2L, 1);
        relations.insertFollowing(2L, 4L, 3L, 1);
    }

    @AfterEach
    void closeSession() {
        if (session != null) session.close();
    }

    @Test
    void filtersBeforePagingAndBreaksTiesWithoutPinning() {
        assertThat(posts.listFeedFollowing(1, 2, 0)).extracting(KnowPostFeedRow::getId)
                .containsExactly(103L, 102L);
        assertThat(posts.listFeedFollowing(1, 2, 2)).extracting(KnowPostFeedRow::getId).containsExactly(101L);
        assertThat(posts.listFeedFollowing(1, 2, 4)).isEmpty();
        assertThat(posts.listFeedFollowing(4, 10, 0)).singleElement()
                .extracting(KnowPostFeedRow::getId, KnowPostFeedRow::getAuthorNickname).containsExactly(201L, "B");
        assertThat(posts.listFeedFollowing(5, 10, 0)).isEmpty();
    }

    @Test
    void followsCurrentVisibilityAndRepeatFollowChanges() {
        posts.updateVisibility(103L, 2L, "private");
        posts.softDelete(102L, 2L);
        assertThat(posts.listFeedFollowing(1, 10, 0)).extracting(KnowPostFeedRow::getId).containsExactly(101L);
        relations.cancelFollowing(1L, 2L);
        assertThat(posts.listFeedFollowing(1, 10, 0)).isEmpty();
        relations.insertFollowing(3L, 1L, 2L, 1);
        assertThat(posts.listFeedFollowing(1, 10, 0)).extracting(KnowPostFeedRow::getId).containsExactly(101L);
        relations.cancelFollowing(1L, 2L);
        assertThat(posts.listFeedFollowing(1, 10, 0)).isEmpty();
    }

    @Test
    void authorWithNoVisiblePostsDoesNotFallBackToPublicFeed() {
        posts.updateVisibility(201L, 3L, "private");
        assertThat(posts.listFeedFollowing(4, 10, 0)).isEmpty();
        assertThat(posts.listFeedPublic(10, 0)).extracting(KnowPostFeedRow::getId)
                .containsExactlyInAnyOrder(101L, 102L, 103L);
        assertThat(posts.listMyPublished(3L, 10, 0)).extracting(KnowPostFeedRow::getId)
                .containsExactly(201L);
    }

    @Test
    void includesNewestPostEvenWhenAuthorIsBeyondFirstPageOfFollows() throws Exception {
        try (var sql = session.getConnection().createStatement()) {
            sql.execute("UPDATE following SET created_at='2025-01-01' WHERE from_user_id=1");
        }
        for (long id = 10; id < 70; id++) relations.insertFollowing(id, 1L, id, 1);
        assertThat(relations.listFollowing(1L, 50, 0)).doesNotContain(2L);
        posts.publish(104L, 2L);
        assertThat(posts.listFeedFollowing(1, 1, 0)).extracting(KnowPostFeedRow::getId).containsExactly(104L);
    }
}
