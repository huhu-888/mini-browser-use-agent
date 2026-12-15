package com.minibrowser.server.m1.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * users 的读写口。
 *
 * <p>**调用方必须传已转小写的 email**：入库前 Service 已统一转小写，
 * 这里再用 {@code findByEmailIgnoreCase} 会多包一层 {@code lower(email)} 函数，
 * 让 {@code uq_users_email} 索引用不上。大小写规则只在一个地方维护，别散两处。
 *
 * <p>只提供两个方法：注册查重、登录取用户。不提供「按 id 查全表」之外的便利方法，
 * 需要什么再加——Repository 里堆用不上的方法，等于给了别人绕开 Service 校验的入口。
 */
public interface UserRepository extends JpaRepository<UserEntity, Long> {

    Optional<UserEntity> findByEmail(String email);

    /**
     * 注册查重用。
     *
     * <p>它只用来**提前**给出友好的 409，不能当作并发安全的保证：
     * 两个请求同时通过 {@code existsByEmail} 再同时插入，唯一约束会让后者失败。
     * 所以 Service 里必须同时捕获唯一约束异常——查重是体验，约束才是正确性。
     */
    boolean existsByEmail(String email);
}
