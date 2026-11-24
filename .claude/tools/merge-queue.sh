#!/usr/bin/env bash

# The expected OID makes GitHub reject a change to the head between CI and enqueue.
enqueue_pull_request() {
    local gh_command="$1" node_id="$2" expected_head="$3"
    "$gh_command" api graphql \
        -f query='mutation($id:ID!,$h:GitObjectID!){enqueuePullRequest(input:{pullRequestId:$id,expectedHeadOid:$h}){mergeQueueEntry{state}}}' \
        -f id="$node_id" -f h="$expected_head"
}
