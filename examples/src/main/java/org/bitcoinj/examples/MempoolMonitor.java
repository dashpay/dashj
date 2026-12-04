/*
 * Copyright 2026 Dash Core Group
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.bitcoinj.examples;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.Service;
import com.google.common.util.concurrent.MoreExecutors;
import org.bitcoinj.core.Block;
import org.bitcoinj.core.CheckpointManager;
import org.bitcoinj.core.BlockChain;
import org.bitcoinj.core.Coin;
import org.bitcoinj.core.Context;
import org.bitcoinj.core.FilteredBlock;
import org.bitcoinj.core.GetDataMessage;
import org.bitcoinj.core.InventoryItem;
import org.bitcoinj.core.InventoryMessage;
import org.bitcoinj.core.MemoryPoolMessage;
import org.bitcoinj.core.Message;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.core.NotFoundMessage;
import org.bitcoinj.core.Peer;
import org.bitcoinj.core.PeerAddress;
import org.bitcoinj.core.PeerGroup;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.TransactionOutput;
import org.bitcoinj.core.Utils;
import org.bitcoinj.core.listeners.BlocksDownloadedEventListener;
import org.bitcoinj.core.listeners.DownloadProgressTracker;
import org.bitcoinj.core.listeners.OnTransactionBroadcastListener;
import org.bitcoinj.core.listeners.PreMessageReceivedEventListener;
import org.bitcoinj.net.NioClientManager;
import org.bitcoinj.net.discovery.ThreeMethodPeerDiscovery;
import org.bitcoinj.params.MainNetParams;
import org.bitcoinj.params.RegTestParams;
import org.bitcoinj.params.TestNet3Params;
import org.bitcoinj.store.BlockStore;
import org.bitcoinj.store.SPVBlockStore;
import org.bitcoinj.utils.BriefLogFormatter;
import org.bitcoinj.utils.ContextPropagatingThreadFactory;
import org.bitcoinj.utils.Threading;

import javax.annotation.Nullable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * MempoolMonitor watches the Dash P2P network mempool and periodically reports how many unconfirmed
 * transactions there are, how many bytes they occupy, and how many of them look like "spam".
 *
 * <p>How it works:</p>
 * <ul>
 *     <li>It syncs block <i>headers</i> first (fast catch-up is set to "now"), then switches to full blocks
 *         at the chain tip. Full blocks are needed so that when a block is mined we know exactly which
 *         transactions leave the mempool.</li>
 *     <li>No wallet is used, so no bloom filter is ever sent and remote peers relay <i>every</i> transaction
 *         inventory to us.</li>
 *     <li>Transaction inventories are intercepted before {@link Peer} sees them and are fetched by this class
 *         with a bounded number of in-flight {@code getdata} requests. {@link Peer} would otherwise disconnect
 *         when more than 100 transaction downloads are outstanding, which happens immediately during a spam
 *         flood or when the full mempool is dumped to us.</li>
 *     <li>Only a small summary of each transaction is retained (size, input/output counts, dust count), never
 *         the {@link Transaction} itself, so memory stays flat even with hundreds of thousands of fat
 *         spam transactions in the pool.</li>
 *     <li>Periodically the whole remote mempool is re-queried ({@code mempool} followed by a ping) so that
 *         transactions that were evicted or expired remotely are dropped locally too.</li>
 * </ul>
 *
 * <p>Spam heuristic: the current spam transactions have a single input and thousands of outputs of 546
 * duffs. A transaction is counted as spam when it has at least {@code --spam-min-outputs} outputs and at
 * least {@code --spam-dust-ratio} of them are worth {@code --spam-value} duffs or less. All three are
 * tunable, as is an optional maximum input count.</p>
 *
 * <p>Usage: {@code MempoolMonitor [mainnet|testnet|regtest] [options]}</p>
 *
 * <p>Note that full blocks contain v20 and later coinbase special transactions, whose signatures are
 * parsed by the dashj-bls native library. If {@code libdashjbls} is not on {@code java.library.path} the
 * first full block will kill the connection manager, so run this with that path set.</p>
 */
public class MempoolMonitor {

    // ---------------------------------------------------------------------------------------------
    // Tunables (all overridable on the command line)
    // ---------------------------------------------------------------------------------------------

    /** Outputs worth this many duffs or less count as dust for the spam heuristic. */
    private static Coin spamValue = Coin.valueOf(546);
    /** A transaction needs at least this many outputs before it can be considered spam. */
    private static int spamMinOutputs = 50;
    /** ...and at least this fraction of them must be dust. */
    private static double spamDustRatio = 0.9;
    /** Optional cap on the number of inputs a spam transaction may have. 0 disables the check. */
    private static int spamMaxInputs = 0;
    /** How often to print a report. */
    private static int reportSeconds = 30;
    /** How often to reconcile our view of the mempool with a peer's. 0 disables reconciliation. */
    private static int reconcileSeconds = 300;
    /** Maximum number of peers to connect to. */
    private static int maxConnections = 6;
    /** Optional CSV file to append each report to. */
    private static File csvFile = null;
    /** Directory for the block store. */
    private static File directory = new File(".");
    /** Checkpoints file, so a fresh store does not have to sync from the genesis block. */
    private static File checkpointsFile = null;

    /** Maximum number of transactions we will have outstanding in getdata requests at any one time. */
    private static final int MAX_IN_FLIGHT = 200;
    /** Maximum number of items we put into a single getdata message. */
    private static final int MAX_GETDATA_BATCH = 100;
    /** Give up on a requested transaction after this long; reconciliation will pick it up again later. */
    private static final long DOWNLOAD_TIMEOUT_MS = 90_000;
    /** How often the download pump runs. */
    private static final long PUMP_INTERVAL_MS = 250;
    /** Give up on a mempool reconciliation whose pong never arrived. */
    private static final long RECONCILE_TIMEOUT_MS = 180_000;

    // ---------------------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------------------

    /** Everything we believe is currently in the mempool, by txid. */
    private static final ConcurrentHashMap<Sha256Hash, TxSummary> mempool = new ConcurrentHashMap<Sha256Hash, TxSummary>();
    /** Announced to us but not yet requested. Insertion ordered so we fetch oldest first. */
    private static final LinkedHashMap<Sha256Hash, Peer> announced = new LinkedHashMap<Sha256Hash, Peer>();
    /** Requested but not yet received, mapped to the time the request was sent. */
    private static final ConcurrentHashMap<Sha256Hash, Long> inFlight = new ConcurrentHashMap<Sha256Hash, Long>();

    private static final AtomicLong totalAnnounced = new AtomicLong();
    private static final AtomicLong totalDownloaded = new AtomicLong();
    private static final AtomicLong totalNotFound = new AtomicLong();
    private static final AtomicLong totalTimedOut = new AtomicLong();
    private static final AtomicLong minedSinceReport = new AtomicLong();
    private static final AtomicLong addedSinceReport = new AtomicLong();
    private static final AtomicLong evictedSinceReport = new AtomicLong();
    private static final AtomicBoolean synced = new AtomicBoolean(false);

    private static NetworkParameters params;
    private static BlockChain chain;
    private static PeerGroup peerGroup;
    private static Context context;

    private static volatile String lastBlockLine = "(none yet)";

    /** Non-null while a mempool reconciliation is in progress. */
    private static final AtomicReference<Reconcile> reconcile = new AtomicReference<Reconcile>();

    /** One in-progress mempool reconciliation: which peer was asked, when, and what it has listed so far. */
    private static class Reconcile {
        final Peer peer;
        final long startedAt;
        final Set<Sha256Hash> seen = Collections.synchronizedSet(new HashSet<Sha256Hash>());

        Reconcile(Peer peer, long startedAt) {
            this.peer = peer;
            this.startedAt = startedAt;
        }
    }

    private static final SimpleDateFormat TIMESTAMP = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

    /**
     * The handful of facts we keep about a mempool transaction. Deliberately tiny: a spam transaction with
     * thousands of outputs would otherwise cost hundreds of kilobytes of heap each.
     */
    private static class TxSummary {
        final int size;
        final int inputs;
        final int outputs;
        final int dustOutputs;
        final boolean spam;
        final long firstSeen;

        TxSummary(Transaction tx, long firstSeen) {
            this.size = tx.getMessageSize();
            this.inputs = tx.getInputs().size();
            List<TransactionOutput> outs = tx.getOutputs();
            this.outputs = outs.size();
            int dust = 0;
            for (TransactionOutput out : outs) {
                Coin value = out.getValue();
                if (value != null && value.compareTo(spamValue) <= 0)
                    dust++;
            }
            this.dustOutputs = dust;
            this.firstSeen = firstSeen;
            this.spam = isSpam(this.inputs, this.outputs, dust);
        }

        static boolean isSpam(int inputs, int outputs, int dustOutputs) {
            if (outputs < spamMinOutputs)
                return false;
            if (spamMaxInputs > 0 && inputs > spamMaxInputs)
                return false;
            return dustOutputs >= spamDustRatio * outputs;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Startup
    // ---------------------------------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        BriefLogFormatter.init();

        String network = "mainnet";
        for (String arg : args) {
            if (arg.startsWith("--")) {
                if (!parseOption(arg)) {
                    usage();
                    return;
                }
            } else {
                network = arg;
            }
        }

        String filePrefix;
        String defaultCheckpoints;
        if (network.equals("testnet") || network.equals("test")) {
            params = TestNet3Params.get();
            filePrefix = "mempool-monitor-testnet";
            defaultCheckpoints = "checkpoints-testnet.txt";
        } else if (network.equals("regtest")) {
            params = RegTestParams.get();
            filePrefix = "mempool-monitor-regtest";
            defaultCheckpoints = null;
        } else if (network.equals("mainnet") || network.equals("main") || network.equals("prod")) {
            params = MainNetParams.get();
            filePrefix = "mempool-monitor";
            defaultCheckpoints = "checkpoints.txt";
        } else {
            System.err.println("Unknown network: " + network);
            usage();
            return;
        }

        context = Context.getOrCreate(params);
        Context.propagate(context);

        System.out.println("Network               : " + params.getId());
        System.out.println("Report interval       : " + reportSeconds + "s");
        System.out.println("Mempool reconcile     : " + (reconcileSeconds > 0 ? reconcileSeconds + "s" : "disabled"));
        System.out.println("Spam rule             : >= " + spamMinOutputs + " outputs, >= "
                + String.format("%.0f%%", spamDustRatio * 100) + " of them <= " + spamValue.toFriendlyString()
                + (spamMaxInputs > 0 ? ", <= " + spamMaxInputs + " inputs" : ""));
        System.out.println();

        File chainFile = new File(directory, filePrefix + ".spvchain");
        boolean freshStore = !chainFile.exists();
        BlockStore blockStore = new SPVBlockStore(params, chainFile);

        // Only on a brand new store: rewinding an existing one to a checkpoint would throw away work.
        if (freshStore)
            applyCheckpoints(blockStore, defaultCheckpoints);

        chain = new BlockChain(params, blockStore);
        System.out.println("Starting from height " + chain.getBestChainHeight());

        // No wallet and no DashSystem: we want every transaction inventory, not a filtered subset, and we
        // have no use for the masternode list, quorums or CoinJoin machinery here.
        // Own the connection manager so that a failure in its selector loop is reported. An Error thrown
        // while parsing a message (a missing native library, for instance) escapes bitcoinj's catch of
        // Exception and kills the loop: every peer then drops and no reconnect can ever succeed, which
        // otherwise looks like a silent network outage.
        NioClientManager connectionManager = new NioClientManager();
        connectionManager.addListener(new Service.Listener() {
            @Override
            public void failed(Service.State from, Throwable failure) {
                System.err.println("The peer connection manager died and cannot be restarted; exiting.");
                failure.printStackTrace();
                Runtime.getRuntime().halt(1);
            }
        }, MoreExecutors.directExecutor());
        peerGroup = new PeerGroup(params, chain, connectionManager);
        peerGroup.setUserAgent("MempoolMonitor", "1.0");
        peerGroup.setMaxConnections(maxConnections);
        peerGroup.setUseLocalhostPeerWhenPossible(params == RegTestParams.get());
        peerGroup.setBloomFilteringEnabled(false);
        // Download headers for the whole chain and only full blocks once we reach the tip.
        peerGroup.setFastCatchupTimeSecs(Utils.currentTimeSeconds());

        if (params == RegTestParams.get()) {
            peerGroup.addAddress(new PeerAddress(params, InetAddress.getByName("127.0.0.1"), params.getPort()));
        } else {
            peerGroup.addPeerDiscovery(new ThreeMethodPeerDiscovery(params));
        }

        peerGroup.addPreMessageReceivedEventListener(Threading.SAME_THREAD, INVENTORY_FILTER);
        peerGroup.addOnTransactionBroadcastListener(Threading.SAME_THREAD, TX_LISTENER);
        peerGroup.addBlocksDownloadedEventListener(Threading.SAME_THREAD, BLOCK_LISTENER);

        peerGroup.start();

        System.out.println("Syncing block headers, this can take a while on first run ...");
        peerGroup.startBlockChainDownload(new DownloadProgressTracker() {
            @Override
            protected void doneDownload() {
                // Can be called again if the download peer is replaced, so only act the first time.
                if (!synced.compareAndSet(false, true))
                    return;
                System.out.println("Chain sync complete at height " + chain.getBestChainHeight()
                        + ". Fetching the current mempool ...");
                scheduleImmediateReconcile();
            }
        });

        // The thread factory propagates the Context to each worker once, rather than on every task.
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
                new ContextPropagatingThreadFactory("mempool-monitor"));
        scheduler.scheduleWithFixedDelay(PUMP, PUMP_INTERVAL_MS, PUMP_INTERVAL_MS, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(REPORT, reportSeconds, reportSeconds, TimeUnit.SECONDS);
        if (reconcileSeconds > 0)
            scheduler.scheduleWithFixedDelay(RECONCILE, reconcileSeconds, reconcileSeconds, TimeUnit.SECONDS);

        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                System.out.println("\nShutting down ...");
                scheduler.shutdownNow();
                peerGroup.stop();
            }
        }));

        System.out.println("Monitoring. Press Ctrl-C to quit.");
        try {
            Thread.sleep(Long.MAX_VALUE);
        } catch (InterruptedException ignored) {
        }
    }

    /**
     * Seeds a new block store from a checkpoints file so that only recent headers have to be downloaded.
     * Without this, a first run on mainnet or testnet syncs the chain from the genesis block.
     */
    private static void applyCheckpoints(BlockStore blockStore, String defaultCheckpoints) {
        File file = checkpointsFile;
        if (file == null && defaultCheckpoints != null) {
            file = new File(directory, defaultCheckpoints);
            if (!file.exists())
                file = new File(defaultCheckpoints);
        }
        if (file == null)
            return;
        if (!file.exists()) {
            System.out.println("No checkpoints file at " + file.getAbsolutePath()
                    + ", syncing from the genesis block. Pass --checkpoints=<file> to avoid this.");
            return;
        }
        FileInputStream stream = null;
        try {
            stream = new FileInputStream(file);
            CheckpointManager.checkpoint(params, stream, blockStore, Utils.currentTimeSeconds());
            System.out.println("Checkpointed from " + file.getName() + " to height "
                    + blockStore.getChainHead().getHeight());
        } catch (Exception x) {
            System.out.println("Could not apply " + file + ": " + x.getMessage()
                    + ". Syncing from the genesis block instead.");
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Network listeners
    // ---------------------------------------------------------------------------------------------

    /**
     * Takes transaction inventories out of the message stream before {@link Peer} can act on them, so that we
     * control how many transactions are downloaded at once. Everything else is passed through untouched.
     */
    private static final PreMessageReceivedEventListener INVENTORY_FILTER = new PreMessageReceivedEventListener() {
        @Override
        public Message onPreMessageReceived(Peer peer, Message m) {
            // NotFoundMessage extends InventoryMessage, so it has to be tested for first.
            if (m instanceof NotFoundMessage) {
                for (InventoryItem item : ((NotFoundMessage) m).getItems()) {
                    if (isTransactionType(item.type) && inFlight.remove(item.hash) != null)
                        totalNotFound.incrementAndGet();
                }
                return m;
            }
            if (!(m instanceof InventoryMessage))
                return m;

            InventoryMessage inv = (InventoryMessage) m;
            InventoryMessage passThrough = null;
            Reconcile inProgress = reconcile.get();
            if (inProgress != null && inProgress.peer != peer)
                inProgress = null;

            for (InventoryItem item : inv.getItems()) {
                if (isTransactionType(item.type)) {
                    if (inProgress != null)
                        inProgress.seen.add(item.hash);
                    noteAnnouncement(item.hash, peer);
                } else {
                    if (passThrough == null)
                        passThrough = new InventoryMessage(params);
                    passThrough.addItem(item);
                }
            }
            // Returning null drops the message; the Peer never issues its own getdata for these transactions.
            return passThrough;
        }
    };

    /** Called for every transaction that arrives, whether we asked a given peer for it or not. */
    private static final OnTransactionBroadcastListener TX_LISTENER = new OnTransactionBroadcastListener() {
        @Override
        public void onTransaction(Peer peer, Transaction tx) {
            Sha256Hash txid = tx.getTxId();
            inFlight.remove(txid);
            synchronized (announced) {
                announced.remove(txid);
            }
            TxSummary summary;
            try {
                summary = new TxSummary(tx, System.currentTimeMillis());
            } catch (RuntimeException x) {
                // A malformed or unparseable transaction is not worth killing the network thread over.
                return;
            }
            if (mempool.put(txid, summary) == null) {
                totalDownloaded.incrementAndGet();
                addedSinceReport.incrementAndGet();
            }
        }
    };

    /** Removes mined transactions from our view of the mempool. */
    private static final BlocksDownloadedEventListener BLOCK_LISTENER = new BlocksDownloadedEventListener() {
        @Override
        public void onBlocksDownloaded(Peer peer, Block block, @Nullable FilteredBlock filteredBlock, int blocksLeft) {
            List<Transaction> txs = block.getTransactions();
            if (txs == null || txs.isEmpty())
                return; // a bare header, which is all we get until the chain tip is reached
            int removed = 0;
            long removedBytes = 0;
            int removedSpam = 0;
            synchronized (announced) {
                for (Transaction tx : txs) {
                    Sha256Hash txid = tx.getTxId();
                    TxSummary summary = mempool.remove(txid);
                    if (summary != null) {
                        removed++;
                        removedBytes += summary.size;
                        if (summary.spam)
                            removedSpam++;
                    }
                    // Whether or not we had it, stop trying to fetch it: it is confirmed now.
                    inFlight.remove(txid);
                    announced.remove(txid);
                }
            }
            minedSinceReport.addAndGet(removed);
            lastBlockLine = String.format("height %,d %s%n                     %,d txs, %,d were in our pool (%s, %,d spam)",
                    chain.getBestChainHeight(), block.getHashAsString(), txs.size(), removed,
                    formatBytes(removedBytes), removedSpam);
        }
    };

    private static boolean isTransactionType(InventoryItem.Type type) {
        return type == InventoryItem.Type.Transaction
                || type == InventoryItem.Type.TransactionLockRequest
                || type == InventoryItem.Type.DarkSendTransaction;
    }

    private static void noteAnnouncement(Sha256Hash txid, Peer peer) {
        if (mempool.containsKey(txid) || inFlight.containsKey(txid))
            return;
        synchronized (announced) {
            if (announced.put(txid, peer) == null)
                totalAnnounced.incrementAndGet();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Download pump
    // ---------------------------------------------------------------------------------------------

    /** One transaction we have decided to fetch, and the peer to fetch it from. */
    private static class Request {
        final Peer peer;
        final Sha256Hash txid;

        Request(Peer peer, Sha256Hash txid) {
            this.peer = peer;
            this.txid = txid;
        }
    }

    /**
     * Issues getdata requests for announced transactions, keeping at most {@link #MAX_IN_FLIGHT} outstanding,
     * and expires requests that were never answered.
     */
    private static final Runnable PUMP = new Runnable() {
        @Override
        public void run() {
            try {
                expireStaleRequests();
                abandonStaleReconcile();

                if (!synced.get())
                    return; // let the chain sync finish before competing for bandwidth

                int capacity = MAX_IN_FLIGHT - inFlight.size();
                if (capacity <= 0)
                    return;

                List<Peer> connected = peerGroup.getConnectedPeers();
                if (connected.isEmpty())
                    return;

                // Drain the queue under the lock but do the network writes outside it, so a slow or
                // backed up socket never blocks the peer threads that are adding announcements.
                List<Request> toRequest = new ArrayList<Request>();
                int taken = 0;
                long now = System.currentTimeMillis();
                synchronized (announced) {
                    Iterator<Map.Entry<Sha256Hash, Peer>> it = announced.entrySet().iterator();
                    while (it.hasNext() && taken < capacity) {
                        Map.Entry<Sha256Hash, Peer> entry = it.next();
                        Sha256Hash txid = entry.getKey();
                        it.remove();
                        if (mempool.containsKey(txid) || inFlight.containsKey(txid))
                            continue;

                        Peer peer = entry.getValue();
                        if (peer == null || !connected.contains(peer))
                            peer = connected.get(taken % connected.size());

                        toRequest.add(new Request(peer, txid));
                        inFlight.put(txid, now);
                        taken++;
                    }
                }

                Map<Peer, GetDataMessage> batches = new HashMap<Peer, GetDataMessage>();
                for (Request request : toRequest) {
                    Peer peer = request.peer;
                    GetDataMessage getdata = batches.get(peer);
                    if (getdata == null) {
                        getdata = new GetDataMessage(params);
                        batches.put(peer, getdata);
                    }
                    // Ask for it as a plain transaction even when it was announced as a CoinJoin
                    // broadcast: we only want the transaction itself, not the masternode wrapper.
                    getdata.addItem(new InventoryItem(InventoryItem.Type.Transaction, request.txid));
                    if (getdata.getItems().size() >= MAX_GETDATA_BATCH) {
                        sendQuietly(peer, getdata);
                        batches.remove(peer);
                    }
                }
                for (Map.Entry<Peer, GetDataMessage> entry : batches.entrySet())
                    sendQuietly(entry.getKey(), entry.getValue());
            } catch (Throwable t) {
                // A scheduled task that throws is a scheduled task that never runs again.
                System.err.println("mempool download pump failed: " + t);
            }
        }
    };

    private static void expireStaleRequests() {
        long cutoff = System.currentTimeMillis() - DOWNLOAD_TIMEOUT_MS;
        for (Map.Entry<Sha256Hash, Long> entry : inFlight.entrySet()) {
            if (entry.getValue() < cutoff && inFlight.remove(entry.getKey()) != null)
                totalTimedOut.incrementAndGet();
        }
    }

    private static void sendQuietly(Peer peer, Message message) {
        try {
            peer.sendMessage(message);
        } catch (Exception x) {
            // Peer went away between us picking it and sending. The transactions will be re-announced or
            // picked up by the next reconciliation.
            if (message instanceof GetDataMessage) {
                for (InventoryItem item : ((GetDataMessage) message).getItems())
                    inFlight.remove(item.hash);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Mempool reconciliation
    // ---------------------------------------------------------------------------------------------

    private static void scheduleImmediateReconcile() {
        Context.propagate(context);
        new ContextPropagatingThreadFactory("mempool-initial-fetch").newThread(RECONCILE).start();
    }

    /**
     * Asks a peer for its whole mempool and then pings it. Because a peer answers messages in order, the pong
     * tells us the inventory dump is finished, at which point anything we hold that the peer did not mention
     * has been evicted or expired remotely and can be dropped.
     */
    private static final Runnable RECONCILE = new Runnable() {
        @Override
        public void run() {
            if (!synced.get() || reconcile.get() != null)
                return;

            final Peer peer = peerGroup.getDownloadPeer();
            if (peer == null)
                return;

            final Reconcile attempt = new Reconcile(peer, System.currentTimeMillis());
            if (!reconcile.compareAndSet(null, attempt))
                return;

            try {
                peer.sendMessage(new MemoryPoolMessage());
                ListenableFuture<Long> pong = peer.ping();
                pong.addListener(new Runnable() {
                    @Override
                    public void run() {
                        // Only act if this attempt is still the live one: it may have been abandoned by
                        // abandonStaleReconcile() if the peer took too long, in which case the set is partial.
                        if (reconcile.compareAndSet(attempt, null))
                            finishReconcile(attempt);
                    }
                }, MoreExecutors.directExecutor());
            } catch (Throwable t) {
                reconcile.compareAndSet(attempt, null);
                System.err.println("mempool reconciliation failed: " + t);
            }
        }
    };

    /** Drops a reconciliation whose pong never came back, so the next one is not blocked forever. */
    private static void abandonStaleReconcile() {
        Reconcile attempt = reconcile.get();
        if (attempt != null && System.currentTimeMillis() - attempt.startedAt > RECONCILE_TIMEOUT_MS)
            reconcile.compareAndSet(attempt, null);
    }

    private static void finishReconcile(Reconcile attempt) {
        // An empty answer means the peer declined to dump its mempool rather than that it holds nothing,
        // so do not throw our whole view away on that basis.
        if (attempt.seen.isEmpty())
            return;
        int evicted = 0;
        for (Map.Entry<Sha256Hash, TxSummary> entry : mempool.entrySet()) {
            // Leave alone anything that arrived after the query went out: the peer could not have listed it.
            if (entry.getValue().firstSeen > attempt.startedAt)
                continue;
            if (!attempt.seen.contains(entry.getKey()) && mempool.remove(entry.getKey()) != null)
                evicted++;
        }
        evictedSinceReport.addAndGet(evicted);
    }

    // ---------------------------------------------------------------------------------------------
    // Reporting
    // ---------------------------------------------------------------------------------------------

    private static final Runnable REPORT = new Runnable() {
        @Override
        public void run() {
            try {
                report();
            } catch (Throwable t) {
                System.err.println("mempool report failed: " + t);
            }
        }
    };

    private static void report() {
        int count = 0;
        long totalSize = 0;
        int spamCount = 0;
        long spamSize = 0;
        int cleanCount = 0;
        long cleanSize = 0;

        TxSummary biggest = null;
        for (TxSummary summary : mempool.values()) {
            count++;
            totalSize += summary.size;
            if (summary.spam) {
                spamCount++;
                spamSize += summary.size;
            } else {
                cleanCount++;
                cleanSize += summary.size;
            }
            if (biggest == null || summary.size > biggest.size)
                biggest = summary;
        }

        int pendingDownloads;
        synchronized (announced) {
            pendingDownloads = announced.size();
        }
        long added = addedSinceReport.getAndSet(0);
        long mined = minedSinceReport.getAndSet(0);
        long evicted = evictedSinceReport.getAndSet(0);
        String now = TIMESTAMP.format(new Date());

        StringBuilder sb = new StringBuilder();
        sb.append("\n===== Dash mempool ").append(now).append(" =====\n");
        sb.append(String.format("  chain            : %s height %,d%s%n", params.getId(), chain.getBestChainHeight(),
                synced.get() ? "" : " (syncing)"));
        sb.append(String.format("  peers            : %d connected%n", peerGroup.numConnectedPeers()));
        sb.append(String.format("  PENDING TXS      : %,d%n", count));
        sb.append(String.format("  TOTAL SIZE       : %s (%,d bytes)%n", formatBytes(totalSize), totalSize));
        sb.append(String.format("  NON-SPAM TXS     : %,d  (%s)%n", cleanCount, formatBytes(cleanSize)));
        sb.append(String.format("  spam txs         : %,d  (%s)%s%n", spamCount, formatBytes(spamSize),
                count > 0 ? String.format(", %.1f%% of pool", 100.0 * spamCount / count) : ""));
        sb.append(String.format("  since last report: +%,d new, -%,d mined, -%,d evicted%n", added, mined, evicted));
        sb.append(String.format("  downloads        : %,d queued, %,d in flight, %,d not found, %,d timed out%n",
                pendingDownloads, inFlight.size(), totalNotFound.get(), totalTimedOut.get()));
        sb.append(String.format("  seen since start : %,d announced, %,d downloaded%n",
                totalAnnounced.get(), totalDownloaded.get()));
        if (biggest != null)
            sb.append(String.format("  largest pending  : %s, %,d in / %,d out (%,d dust)%s%n", formatBytes(biggest.size),
                    biggest.inputs, biggest.outputs, biggest.dustOutputs, biggest.spam ? ", spam" : ""));
        sb.append(String.format("  last block       : %s%n", lastBlockLine));
        if (peerGroup.numConnectedPeers() == 0)
            sb.append("  WARNING          : no peers connected, the figures above are stale\n");
        System.out.print(sb);

        if (csvFile != null)
            appendCsv(now, count, totalSize, cleanCount, cleanSize, spamCount, spamSize, pendingDownloads);
    }

    private static void appendCsv(String now, int count, long totalSize, int cleanCount, long cleanSize,
                                  int spamCount, long spamSize, int pendingDownloads) {
        boolean needHeader = !csvFile.exists() || csvFile.length() == 0;
        PrintWriter out = null;
        try {
            out = new PrintWriter(new FileWriter(csvFile, true));
            if (needHeader)
                out.println("timestamp,height,pending,total_size,non_spam,non_spam_size,spam,spam_size,queued");
            out.printf("%s,%d,%d,%d,%d,%d,%d,%d,%d%n", now, chain.getBestChainHeight(), count, totalSize,
                    cleanCount, cleanSize, spamCount, spamSize, pendingDownloads);
        } catch (IOException x) {
            System.err.println("could not write " + csvFile + ": " + x.getMessage());
        } finally {
            if (out != null)
                out.close();
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024)
            return bytes + " B";
        if (bytes < 1024 * 1024)
            return String.format("%.1f KiB", bytes / 1024.0);
        return String.format("%.2f MiB", bytes / (1024.0 * 1024.0));
    }

    // ---------------------------------------------------------------------------------------------
    // Command line
    // ---------------------------------------------------------------------------------------------

    private static boolean parseOption(String arg) {
        int eq = arg.indexOf('=');
        String key = eq < 0 ? arg.substring(2) : arg.substring(2, eq);
        String value = eq < 0 ? "" : arg.substring(eq + 1);
        try {
            if (key.equals("interval")) {
                reportSeconds = Integer.parseInt(value);
            } else if (key.equals("reconcile")) {
                reconcileSeconds = Integer.parseInt(value);
            } else if (key.equals("peers")) {
                maxConnections = Integer.parseInt(value);
            } else if (key.equals("spam-value")) {
                spamValue = Coin.valueOf(Long.parseLong(value));
            } else if (key.equals("spam-min-outputs")) {
                spamMinOutputs = Integer.parseInt(value);
            } else if (key.equals("spam-dust-ratio")) {
                spamDustRatio = Double.parseDouble(value);
            } else if (key.equals("spam-max-inputs")) {
                spamMaxInputs = Integer.parseInt(value);
            } else if (key.equals("csv")) {
                csvFile = new File(value);
            } else if (key.equals("dir")) {
                directory = new File(value);
            } else if (key.equals("checkpoints")) {
                checkpointsFile = new File(value);
            } else {
                System.err.println("Unknown option: " + arg);
                return false;
            }
        } catch (NumberFormatException x) {
            System.err.println("Bad value for " + key + ": " + value);
            return false;
        }
        return true;
    }

    private static void usage() {
        System.err.println("Usage: MempoolMonitor [mainnet|testnet|regtest] [options]");
        System.err.println();
        System.err.println("  --interval=30           seconds between reports");
        System.err.println("  --reconcile=300         seconds between full mempool re-queries, 0 to disable");
        System.err.println("  --peers=6               maximum peer connections");
        System.err.println("  --spam-value=546        outputs worth this many duffs or less count as dust");
        System.err.println("  --spam-min-outputs=50   minimum outputs before a tx can be called spam");
        System.err.println("  --spam-dust-ratio=0.9   fraction of outputs that must be dust");
        System.err.println("  --spam-max-inputs=0     maximum inputs a spam tx may have, 0 for no limit");
        System.err.println("  --csv=file.csv          append each report to a CSV file");
        System.err.println("  --dir=.                 directory for the block store");
        System.err.println("  --checkpoints=file      checkpoints file; defaults to checkpoints[-testnet].txt");
    }
}
