package net.kigawa.kivra.github

/**
 * Port for the one body write a self-development Run needs: moving the `kivra-head-sha:` marker of its own pull request to the new head
 * after a verified re-bind (ADR 0014 addendum, U-11 option A).
 *
 * It is deliberately NOT part of [GitHubPort], which is pinned by reflection to have no close, update, merge or force operation. The caller
 * may use it only for a run's own pull request opened by kivra's bot, and only after the new head was verified (see `PrBranchRebaser`).
 */
interface PrClosePort {
    /**
     * Closes pull request [number] without merging it. The branch is left as it is. PATCH is sent once; an unknown outcome is `Unknown`
     * and is not re-sent here (the caller reads the pull request again). Closing a pull request that is already closed is harmless. The
     * answer must name the same pull request and say `closed`, or it is a failure.
     */
    suspend fun closePullRequest(repo: RepoRef, number: Int): GitHubResult<Unit>

    /**
     * Rewrites the `kivra-head-sha:` marker of pull request [number] to [headSha] and leaves every other line of the body as it is (a
     * person's edits are never replaced). The current body is read first, so only the marker line changes; the answer is read back, and a
     * body that does not then carry [headSha] is a failure. A transport failure is `Unknown` and is not re-sent here.
     */
    suspend fun updateHeadMarker(repo: RepoRef, number: Int, headSha: String): GitHubResult<Unit>
}
