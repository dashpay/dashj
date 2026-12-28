/*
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

package org.bitcoinj.kits;

import org.bitcoinj.core.PeerGroup;
import org.bitcoinj.params.UnitTestParams;
import org.bitcoinj.store.SPVBlockStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class WalletAppKitTest {
    @Rule public final TemporaryFolder directory = new TemporaryFolder();

    @Test
    public void releasesChainFileWhenSetupFailsBeforePeerStartup() throws Exception {
        UnitTestParams params = UnitTestParams.get();
        IllegalStateException failure = new IllegalStateException("setup interrupted");
        WalletAppKit kit = new WalletAppKit(params, directory.getRoot(), "startup") {
            @Override
            protected PeerGroup createPeerGroup() {
                throw failure;
            }
        };
        kit.setAutoSave(false);
        assertSame(failure, assertThrows(IllegalStateException.class, kit::startUp));

        File chainFile = new File(directory.getRoot(), "startup.spvchain");
        SPVBlockStore reopened = new SPVBlockStore(params, chainFile);
        try {
            assertEquals(0, reopened.getChainHead().getHeight());
        } finally {
            reopened.close();
        }
    }
}
