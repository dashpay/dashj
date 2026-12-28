/*
 * Copyright 2013 Google Inc.
 * Copyright 2018 Andreas Schildbach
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

package org.bitcoinj.store;

import com.google.common.base.Stopwatch;
import org.bitcoinj.core.Address;
import org.bitcoinj.core.Block;
import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.core.StoredBlock;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.Utils;
import org.bitcoinj.params.UnitTestParams;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Ignore;
import org.junit.Test;

import java.io.File;
import java.math.BigInteger;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class SPVBlockStoreV2Test {
    private static NetworkParameters UNITTEST;
    private File blockStoreFile;

    @BeforeClass
    public static void setUpClass() throws Exception {
        Utils.resetMocking();
        UNITTEST = UnitTestParams.get();
    }

    @Before
    public void setup() throws Exception {
        blockStoreFile = File.createTempFile("SPVBlockStoreV2", null);
        blockStoreFile.delete();
        blockStoreFile.deleteOnExit();
    }

    @Test
    public void ringCursorMustBeOnARecordBoundary() {
        int start = SPVDirectIOBlockStore.FILE_PROLOGUE_BYTES;
        int end = SPVDirectIOBlockStore.getFileSize(2);
        int next = start + SPVDirectIOBlockStore.RECORD_SIZE;
        assertEquals(start, SPVDirectIOBlockStore.normalizeRingCursor(start, end));
        assertEquals(next, SPVDirectIOBlockStore.normalizeRingCursor(next, end));
        assertEquals(start, SPVDirectIOBlockStore.normalizeRingCursor(end, end));
        assertThrows(IllegalStateException.class, () -> SPVDirectIOBlockStore.normalizeRingCursor(start + 1, end));
    }

    @Test
    public void basics() throws Exception {
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);

        Address to = Address.fromKey(UNITTEST, new ECKey());
        // Check the first block in a new store is the genesis block.
        StoredBlock genesis = store.getChainHead();
        assertEquals(UNITTEST.getGenesisBlock(), genesis.getHeader());
        assertEquals(0, genesis.getHeight());

        // Build a new block.
        StoredBlock b1 = genesis.build(genesis.getHeader().createNextBlock(to).cloneAsHeader());
        store.put(b1);
        store.setChainHead(b1);
        store.close();

        // Check we can get it back out again if we rebuild the store object.
        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);
        StoredBlock b2 = store.get(b1.getHeader().getHash());
        assertEquals(b1, b2);
        // Check the chain head was stored correctly also.
        StoredBlock chainHead = store.getChainHead();
        assertEquals(b1, chainHead);
        store.close();
    }

    @Test(expected = BlockStoreException.class)
    public void twoStores_onSameFile() throws Exception {
        new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);
        new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);
    }

    @Test
    public void twoStores_butSequentially() throws Exception {
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);
        store.close();
        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);
    }

    @Test(expected = BlockStoreException.class)
    public void twoStores_sequentially_butMismatchingCapacity() throws Exception {
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, 10, false);
        store.close();
        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, 20, false);
    }

    @Test
    public void twoStores_sequentially_grow() throws Exception {
        Address to = Address.fromKey(UNITTEST, new ECKey());
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, 10, true);
        final StoredBlock block0 = store.getChainHead();
        final StoredBlock block1 = block0.build(block0.getHeader().createNextBlock(to).cloneAsHeader());
        store.put(block1);
        final StoredBlock block2 = block1.build(block1.getHeader().createNextBlock(to).cloneAsHeader());
        store.put(block2);
        store.setChainHead(block2);
        store.close();

        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, 20, true);
        final StoredBlock read2 = store.getChainHead();
        assertEquals(block2, read2);
        final StoredBlock read1 = read2.getPrev(store);
        assertEquals(block1, read1);
        final StoredBlock read0 = read1.getPrev(store);
        assertEquals(block0, read0);
        store.close();
        assertEquals(SPVDirectIOBlockStore.getFileSize(20), blockStoreFile.length());
    }

    @Test(expected = BlockStoreException.class)
    public void twoStores_sequentially_shrink() throws Exception {
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, 20, true);
        store.close();
        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, 10, true);
    }

    @Test
    @Ignore
    public void performanceTest() throws BlockStoreException {
        // On slow machines, this test could fail. Then either add @Ignore or adapt the threshold and please report to
        // us.
        final int ITERATIONS = 100000;
        final long THRESHOLD_MS = 2000;
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);
        Stopwatch watch = Stopwatch.createStarted();
        for (int i = 0; i < ITERATIONS; i++) {
            // Using i as the nonce so that the block hashes are different.
            Block block = new Block(UNITTEST, 0, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0, 0, i,
                    Collections.<Transaction> emptyList());
            StoredBlock b = new StoredBlock(block, BigInteger.ZERO, i);
            store.put(b);
            store.setChainHead(b);
        }
        assertTrue("took " + watch + " for " + ITERATIONS + " iterations",
                watch.elapsed(TimeUnit.MILLISECONDS) < THRESHOLD_MS);
        store.close();
    }

    @Test(timeout = 10_000)
    public void get_afterFillingToCapacity() throws Exception {
        // Genesis takes the first slot. After capacity - 1 more puts the stored cursor is at the end of the file.
        final int capacity = 10;
        Address to = Address.fromKey(UNITTEST, new ECKey());
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, capacity, false);
        final StoredBlock genesis = store.getChainHead();
        StoredBlock first = null;
        StoredBlock block = genesis;
        for (int i = 1; i < capacity; i++) {
            block = block.build(block.getHeader().createNextBlock(to).cloneAsHeader());
            store.put(block);
            store.setChainHead(block);
            if (first == null)
                first = block;
        }
        final Sha256Hash unknown = Sha256Hash.of(new byte[] { 1 });
        assertNull(store.get(unknown));
        store.close();

        // Reopen with empty caches so that get() has to scan the file.
        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, capacity, false);
        assertNull(store.get(unknown));
        assertEquals(first, store.get(first.getHeader().getHash()));
        assertEquals(genesis, store.get(genesis.getHeader().getHash()));

        // The next put wraps around and replaces the oldest record, which is genesis.
        final StoredBlock next = block.build(block.getHeader().createNextBlock(to).cloneAsHeader());
        store.put(next);
        store.setChainHead(next);
        store.close();

        store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile, capacity, false);
        assertEquals(next, store.getChainHead());
        assertEquals(first, store.get(first.getHeader().getHash()));
        assertNull(store.get(genesis.getHeader().getHash()));
        assertNull(store.get(unknown));
        store.close();
    }

    @Test
    public void clear() throws Exception {
        SPVDirectIOBlockStore store = new SPVDirectIOBlockStore(UNITTEST, blockStoreFile);

        // Build a new block.
        Address to = Address.fromKey(UNITTEST, new ECKey());
        StoredBlock genesis = store.getChainHead();
        StoredBlock b1 = genesis.build(genesis.getHeader().createNextBlock(to).cloneAsHeader());
        store.put(b1);
        store.setChainHead(b1);
        assertEquals(b1.getHeader().getHash(), store.getChainHead().getHeader().getHash());
        store.clear();
        assertNull(store.get(b1.getHeader().getHash()));
        assertEquals(UNITTEST.getGenesisBlock().getHash(), store.getChainHead().getHeader().getHash());
        store.close();
    }
}
