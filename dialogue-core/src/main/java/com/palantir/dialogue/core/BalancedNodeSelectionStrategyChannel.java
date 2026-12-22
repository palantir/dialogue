/*
 * (c) Copyright 2020 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.dialogue.core;

import com.github.benmanes.caffeine.cache.Ticker;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.math.IntMath;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.core.BalancedScoreTracker.ChannelScoreInfo;
import com.palantir.dialogue.core.BalancedScoreTracker.ScoreSnapshot;
import com.palantir.dialogue.futures.DialogueFutures;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.UnsafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/**
 * Chooses nodes to achieve the best possible client-side load balancing, by computing a 'score' for each channel and
 * always routing requests to the channel with the lowest score. See {@link BalancedScoreTracker} for details of what
 * goes into a 'score'.
 *
 * This is intended to be a strict improvement over Round Robin and Random Selection which can leave fast servers
 * underutilized, as it sends the same number to both a slow and fast node. It is *not* appropriate for transactional
 * workloads (where n requests must all land on the same server) or scenarios where cache warming is very important.
 * {@link PinUntilErrorNodeSelectionStrategyChannel} remains the best choice for these.
 */
final class BalancedNodeSelectionStrategyChannel implements LimitedChannel {
    private static final SafeLogger log = SafeLoggerFactory.get(BalancedNodeSelectionStrategyChannel.class);

    private static final int INFLIGHT_COMPARISON_THRESHOLD = 5;
    // When a channel has UNHEALTHY_SCORE_MULTIPLIER times the score of a channel with INFLIGHT_COMPARISON_THRESHOLD
    // active requests, it's considered unhealthy and may not be attempted.
    private static final int UNHEALTHY_SCORE_MULTIPLIER = 2;
    // How much one recent failure adds to a host's score.
    private static final int RECENT_FAILURE_SCORE = (int) BalancedScoreTracker.FAILURE_WEIGHT;

    private final BalancedScoreTracker tracker;
    private final ImmutableList<BalancedChannel> channels;

    BalancedNodeSelectionStrategyChannel(
            ImmutableList<LimitedChannel> channels,
            Random random,
            Ticker ticker,
            TaggedMetricRegistry taggedMetrics,
            String channelName,
            boolean retryCustomQosOnOtherHosts) {
        Preconditions.checkState(channels.size() >= 2, "At least two channels required");
        this.tracker = new BalancedScoreTracker(channels.size(), random, ticker, taggedMetrics, channelName);
        this.channels = IntStream.range(0, channels.size())
                .mapToObj(index -> new BalancedChannel(
                        channels.get(index), tracker.channelStats().get(index), retryCustomQosOnOtherHosts))
                .collect(ImmutableList.toImmutableList());
        log.debug("Initialized", SafeArg.of("count", channels.size()), UnsafeArg.of("channels", channels));
    }

    @Override
    public Optional<ListenableFuture<Response>> maybeExecute(
            Endpoint endpoint, Request request, LimitEnforcement limitEnforcement) {
        ScoreSnapshot[] snapshotsByScore = tracker.getSnapshotsInOrderOfIncreasingScore();
        AvoidedHosts avoidedHosts = AvoidedHosts.get(request);
        if (avoidedHosts != null) {
            rankAvoidedHostsLater(snapshotsByScore, avoidedHosts);
        }

        int giveUpThreshold = Integer.MAX_VALUE;
        for (ScoreSnapshot snapshot : snapshotsByScore) {
            /*
             * If we're considering a channel that has a *drastically* higher score than the last one (i.e. we
             * think it's much worse), then we can often get better outcomes by just refusing to send a
             * request (and queueing) rather than sending something to this known-bad channel.
             *
             * This allows us to avoid sending requests to an unhealthy channel after a node has failed while
             * the concurrency limit on the healthy channel is slowly expanded to meet increased load. Otherwise
             * the assumed concurrency limit base don lower request load on the healthy channel may result in requests
             * being sent to a node that's no longer alive.
             *
             * Note that this functionality is not safe if the preferred channel had zero inflight requests (as this
             * could result in infinite queuing).
             *
             * We skip rather than stop, because on a retry, hosts the call is avoiding are sorted later and may have
             * lower scores than this one. When nothing was re-sorted, every later channel scores at least as
             * high, so they are all skipped and the request is queued as before.
             */
            if (snapshot.getScore() > giveUpThreshold) {
                if (log.isDebugEnabled()) {
                    log.debug(
                            "Skipping channel {} because its score ({}) is not worth sending a request to ({})",
                            SafeArg.of("hostIndex", snapshot.getDelegate().channelIndex()),
                            SafeArg.of("score", snapshot.getScore()),
                            SafeArg.of("giveUpScore", giveUpThreshold));
                }
                continue;
            }
            if (snapshot.getInflight() > INFLIGHT_COMPARISON_THRESHOLD) {
                int newThreshold = IntMath.saturatedMultiply(snapshot.getScore(), UNHEALTHY_SCORE_MULTIPLIER);
                if (log.isDebugEnabled()) {
                    log.debug(
                            "When considering channel {}, giveUpThreshold {} -> {}",
                            SafeArg.of("hostIndex", snapshot.getDelegate().channelIndex()),
                            SafeArg.of("old", giveUpThreshold),
                            SafeArg.of("new", newThreshold));
                }
                giveUpThreshold = newThreshold;
            }

            BalancedChannel channel = channels.get(snapshot.getDelegate().channelIndex());
            Optional<ListenableFuture<Response>> maybe =
                    StickyAttachments.maybeAddStickyToken(channel, endpoint, request, limitEnforcement);
            if (maybe.isPresent()) {
                return maybe;
            }
        }

        return Optional.empty();
    }

    /**
     * Reorders hosts for a retry of a call that some hosts rejected with a custom QoS response. An avoided host will
     * most likely reject the call again, so it goes after every other host with no recent failures, however busy
     * that host is. A busy host can still refuse the request through its concurrency limiter. A host with recent
     * failures may be down, so an avoided host is compared with it as if the avoided host had one more recent
     * failure. The other hosts keep their order, and host scores and concurrency limits, and so the routing of every
     * other request, are unchanged.
     */
    private static void rankAvoidedHostsLater(ScoreSnapshot[] snapshotsByScore, AvoidedHosts avoidedHosts) {
        boolean anyAvoided = false;
        int highestHealthyScore = Integer.MIN_VALUE;
        for (ScoreSnapshot snapshot : snapshotsByScore) {
            if (avoidedHosts.contains(snapshot.getDelegate())) {
                anyAvoided = true;
            } else if (snapshot.getScore() - snapshot.getInflight() < RECENT_FAILURE_SCORE) {
                // A score is the number of requests in flight plus the weight of recent failures.
                highestHealthyScore = Math.max(highestHealthyScore, snapshot.getScore());
            }
        }
        if (anyAvoided) {
            int lowestAvoidedRank = IntMath.saturatedAdd(highestHealthyScore, 1);
            // The sort is stable, so hosts with equal ranks keep their order.
            Arrays.sort(
                    snapshotsByScore,
                    Comparator.comparingInt(snapshot -> rankForRetry(snapshot, avoidedHosts, lowestAvoidedRank)));
        }
    }

    private static int rankForRetry(ScoreSnapshot snapshot, AvoidedHosts avoidedHosts, int lowestAvoidedRank) {
        int score = snapshot.getScore();
        return avoidedHosts.contains(snapshot.getDelegate())
                ? Math.max(IntMath.saturatedAdd(score, RECENT_FAILURE_SCORE), lowestAvoidedRank)
                : score;
    }

    private static final class BalancedChannel implements LimitedChannel {
        private final LimitedChannel delegate;
        private final ChannelScoreInfo channelInfo;
        // Null unless retries after a custom QoS response should avoid this host.
        private final @Nullable Function<Response, Response> markCustomQosSender;

        BalancedChannel(LimitedChannel delegate, ChannelScoreInfo channelInfo, boolean retryCustomQosOnOtherHosts) {
            this.delegate = delegate;
            this.channelInfo = channelInfo;
            this.markCustomQosSender = retryCustomQosOnOtherHosts ? this::markIfCustomQos : null;
        }

        @Override
        public Optional<ListenableFuture<Response>> maybeExecute(
                Endpoint endpoint, Request request, LimitEnforcement limitEnforcement) {
            channelInfo.startRequest();

            Optional<ListenableFuture<Response>> maybe = delegate.maybeExecute(endpoint, request, limitEnforcement);

            if (maybe.isPresent()) {
                channelInfo.observability().markRequestMade();
                DialogueFutures.addDirectCallback(maybe.get(), channelInfo);
                if (markCustomQosSender != null) {
                    // Marks the response before anything downstream can see it, so RetryingChannel always knows
                    // which host sent it.
                    return Optional.of(DialogueFutures.transform(maybe.get(), markCustomQosSender));
                }
                return maybe;
            } else {
                channelInfo.undoStartRequest();
            }
            return Optional.empty();
        }

        private Response markIfCustomQos(Response response) {
            if (Responses.isQosDueToCustom(response)) {
                AvoidedHosts.markSentBy(response, channelInfo);
            }
            return response;
        }

        @Override
        public String toString() {
            return "BalancedChannel{delegate=" + delegate + ", channelInfo=" + channelInfo + '}';
        }
    }

    @VisibleForTesting
    IntStream getScoresForTesting() {
        return tracker.getScoresForTesting();
    }

    @Override
    public String toString() {
        return "BalancedNodeSelectionStrategyChannel{channels=" + channels + ", tracker=" + tracker + '}';
    }
}
