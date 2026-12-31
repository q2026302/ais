package com.gs.ais.repository;

import com.gs.ais.model.entity.Session;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface SessionRepository extends JpaRepository<Session, Long> {

    List<Session> findAllByOrderByUpdatedAtDesc();

    List<Session> findByUserIdOrderByUpdatedAtDesc(Long userId);

    Optional<Session> findFirstByExternalChannelAndExternalChatId(String externalChannel, String externalChatId);

    @Query(value = """
            select s.id
            from sessions s
            where (:sessionId is null or s.id = :sessionId)
              and (:ownerId is null or s.user_id = :ownerId)
              and (:fromTime is null or s.created_at >= :fromTime)
              and (:toTime is null or s.created_at <= :toTime)
              and (instr(lower(coalesce(s.title, '')), lower(:query)) > 0
                or (:numericId is not null and s.id = :numericId))
            order by
              case
                when :sortMode = 'relevance'
                     and lower(coalesce(s.title, '')) = lower(:query) then 0
                when :sortMode = 'relevance'
                     and instr(lower(coalesce(s.title, '')), lower(:query)) = 1 then 1
                when :sortMode = 'relevance' then 2
                else 0
              end,
              s.updated_at desc,
              s.id desc
            limit :limit offset :offset
            """, nativeQuery = true)
    List<Long> searchSessionIds(@Param("query") String query,
                                @Param("numericId") Long numericId,
                                @Param("sessionId") Long sessionId,
                                @Param("ownerId") Long ownerId,
                                @Param("fromTime") LocalDateTime fromTime,
                                @Param("toTime") LocalDateTime toTime,
                                @Param("sortMode") String sortMode,
                                @Param("limit") int limit,
                                @Param("offset") long offset);

    @Query(value = """
            select count(*)
            from sessions s
            where (:sessionId is null or s.id = :sessionId)
              and (:ownerId is null or s.user_id = :ownerId)
              and (:fromTime is null or s.created_at >= :fromTime)
              and (:toTime is null or s.created_at <= :toTime)
              and (instr(lower(coalesce(s.title, '')), lower(:query)) > 0
                or (:numericId is not null and s.id = :numericId))
            """, nativeQuery = true)
    long countSearchSessions(@Param("query") String query,
                             @Param("numericId") Long numericId,
                             @Param("sessionId") Long sessionId,
                             @Param("ownerId") Long ownerId,
                             @Param("fromTime") LocalDateTime fromTime,
                             @Param("toTime") LocalDateTime toTime);

    @Query("select s from Session s where s.id in :ids")
    List<Session> findAllByIdIn(@Param("ids") Collection<Long> ids);
}
