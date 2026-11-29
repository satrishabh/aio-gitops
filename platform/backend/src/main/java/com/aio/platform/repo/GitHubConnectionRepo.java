package com.aio.platform.repo;

import com.aio.platform.domain.GitHubConnection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface GitHubConnectionRepo extends JpaRepository<GitHubConnection, Long> {
    Optional<GitHubConnection> findByOwnerSubject(String ownerSubject);
    List<GitHubConnection> findByGithubUserIdAndStatus(long githubUserId, String status);
}
