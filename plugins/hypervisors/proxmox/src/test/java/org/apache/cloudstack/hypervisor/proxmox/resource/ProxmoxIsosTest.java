// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.
package org.apache.cloudstack.hypervisor.proxmox.resource;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.cloudstack.hypervisor.proxmox.client.ProxmoxApiClient;
import org.apache.cloudstack.hypervisor.proxmox.client.ProxmoxApiException;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ExecResult;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ProxmoxSsh;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ProxmoxSshException;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ScriptedSshLink;
import org.apache.cloudstack.hypervisor.proxmox.ssh.SshTarget;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import org.apache.cloudstack.storage.to.TemplateObjectTO;
import org.junit.Before;
import org.junit.Test;

import com.cloud.agent.api.to.NfsTO;
import com.cloud.storage.DataStoreRole;

public class ProxmoxIsosTest {
    private static final String NODE = "pve1";
    private static final String DIRECTORY = "/var/lib/cloudstack-iso";
    private static final String ENTRY = ProxmoxStorageNames.isoSharedStorageId(DIRECTORY);
    private static final String RELATIVE = "template/tmpl/2/211/211-2-654b5686.iso";
    private static final String SOURCE_KEY = "3|10.0.32.4|/acs/secondary|" + RELATIVE;
    private static final String NAME = ProxmoxIsos.fileName(SOURCE_KEY, RELATIVE);

    private ProxmoxApiClient client;
    private ScriptedSshLink link;
    private ProxmoxIsos isos;
    private String isoPath = DIRECTORY;
    private boolean entryExists;
    private int logins;
    private final Map<String, ExecResult> replies = new LinkedHashMap<>();
    private int pauses;

    @Before
    public void setUp() {
        client = mock(ProxmoxApiClient.class);
        link = new ScriptedSshLink();
        link.answers = command -> {
            for (Map.Entry<String, ExecResult> reply : replies.entrySet()) {
                if (command.contains(reply.getKey())) {
                    return reply.getValue();
                }
            }
            return new ExecResult(0, "", "");
        };
        when(client.findStorage(anyString())).thenAnswer(invocation -> entryExists ? new ProxmoxApiClient.StorageConfig(ENTRY, "dir", null, null, null, "iso", null) : null);
        when(client.getStorageStatus(eq(NODE), anyString())).thenReturn(new ProxmoxApiClient.StorageStatus(true, true, 1L, 1L, 1L));
        isos = new ProxmoxIsos(() -> client, NODE, () -> {
            logins++;
            return ProxmoxSsh.open(new SshTarget("10.0.0.1", 22, "root", null, "pw", null), () -> link);
        }, new ProxmoxSecondaryMounts(() -> ProxmoxSecondaryMounts.DEFAULT_OPTIONS), () -> isoPath, millis -> pauses++);
    }

    private static TemplateObjectTO iso(String path) {
        NfsTO store = new NfsTO("nfs://10.0.32.4/acs/secondary", DataStoreRole.Image);
        store.setNfsVersion("3");
        TemplateObjectTO iso = mock(TemplateObjectTO.class);
        when(iso.getDataStore()).thenReturn(store);
        when(iso.getPath()).thenReturn(path);
        return iso;
    }

    private boolean ran(String text) {
        return !link.commandsWith(text).isEmpty();
    }

    private static void refused(Runnable action, String... words) {
        try {
            action.run();
            fail("no exception");
        } catch (ProxmoxApiException e) {
            for (String word : words) {
                assertTrue(e.getMessage(), e.getMessage().contains(word));
            }
        }
    }

    @Test
    public void theNameOfABindIsFromTheStoreAndTheFileAndKeepsTheExtensionProxmoxLists() {
        assertTrue(NAME, NAME.matches("cs-[0-9a-f]{16}\\.iso"));
        assertEquals(NAME, ProxmoxIsos.fileName(SOURCE_KEY, RELATIVE));
        assertNotEquals(NAME, ProxmoxIsos.fileName(SOURCE_KEY.replace("211", "212"), RELATIVE));
        assertNotEquals(NAME, ProxmoxIsos.fileName(SOURCE_KEY.replace("10.0.32.4", "10.0.32.5"), RELATIVE));
        assertTrue(ProxmoxIsos.fileName(SOURCE_KEY, "a/b.IMG").endsWith(".img"));
        assertEquals(NAME, isos.nameOf(iso(RELATIVE)));
    }

    @Test
    public void theNameOfABindIsTheUuidOfTheIsoInCloudStackWhenThereIsOne() {
        String uuid = "c936cffb-9d93-3547-bae4-9f3b9e5d2c83";
        assertEquals("cs-" + uuid + ".iso", ProxmoxIsos.fileName(uuid, SOURCE_KEY, RELATIVE));
        assertEquals("cs-" + uuid + ".img", ProxmoxIsos.fileName(uuid, SOURCE_KEY, "a/b.img"));
        assertEquals(NAME, ProxmoxIsos.fileName("bad uuid; reboot", SOURCE_KEY, RELATIVE));
        TemplateObjectTO withUuid = iso(RELATIVE);
        when(withUuid.getUuid()).thenReturn(uuid);

        assertEquals("cs-" + uuid + ".iso", isos.nameOf(withUuid));
        assertEquals(ENTRY + ":iso/cs-" + uuid + ".iso", isos.volume(withUuid));
        assertTrue(link.commandsWith("mount --bind").get(0).contains("'" + DIRECTORY + "/template/iso/cs-" + uuid + ".iso'"));
    }

    @Test
    public void theBoundFilesOfAConfigurationAreTheOnesOfTheSharedEntryOnItsCdromDrives() {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("ide2", ENTRY + ":iso/cs-c936cffb-9d93-3547-bae4-9f3b9e5d2c83.iso,media=cdrom,size=9150K");
        config.put("ide3", "none,media=cdrom");
        config.put("ide0", "local:iso/ubuntu.iso,media=cdrom");
        config.put("scsi0", "cs-x:104/vm-104-disk-0.qcow2");

        assertEquals(java.util.Collections.singletonList("cs-c936cffb-9d93-3547-bae4-9f3b9e5d2c83.iso"), ProxmoxIsos.boundNames(config));
    }

    @Test
    public void anIsoIsBoundFromAReadOnlyMountThatIsReleasedAtOnceAndTheVolumeIsInTheSharedEntry() {
        String volume = isos.volume(iso("/" + RELATIVE));

        assertEquals(ENTRY + ":iso/" + NAME, volume);
        verify(client).createSharedIsoStorage(ENTRY, DIRECTORY);
        String mount = link.commandsWith("mount -t nfs").get(0);
        assertTrue(mount, mount.contains("-o 'ro,vers=3,soft,timeo=30,retrans=2,nosharecache' '10.0.32.4:/acs/secondary'"));
        String directory = mount.substring(mount.indexOf('\'') + 1, mount.indexOf('\'', mount.indexOf('\'') + 1));
        String target = DIRECTORY + "/template/iso/" + NAME;
        String bind = link.commandsWith("mount --bind").get(0);
        assertTrue(bind, bind.contains("mkdir -p '" + DIRECTORY + "/template/iso'") && bind.contains("awk -v t='" + target + "' '$2==t{f=1} END{exit !f}' /proc/mounts"));
        assertFalse(bind, bind.contains("mountpoint"));
        assertTrue(bind, bind.contains("&& ! test -s '" + target + "'; then timeout 30 umount '" + target + "' || timeout 30 umount -l '" + target + "'"));
        assertTrue(bind, bind.contains("mount --bind '" + directory + "/" + RELATIVE + "' '" + target + "'") && bind.contains("mount -o remount,bind,ro '" + target + "'"));
        assertTrue(ran("test -f '" + directory + "/" + RELATIVE + "'"));
        assertTrue(ran("test -s '" + target + "'"));
        // the temporary mount is released after the bind; the bind keeps the NFS mount alive
        assertTrue(link.commands.indexOf(bind) < link.commands.indexOf(link.commandsWith("umount '" + directory + "'").get(0)));
    }

    @Test
    public void theEntryIsNotCreatedAgainOnceItExistsAndAnEntryAnotherHostMadeAMomentAgoCounts() {
        entryExists = true;
        isos.volume(iso(RELATIVE));
        verify(client, never()).createSharedIsoStorage(anyString(), anyString());

        entryExists = false;
        doThrow(new ProxmoxApiException("storage ID '" + ENTRY + "' already defined")).when(client).createSharedIsoStorage(ENTRY, DIRECTORY);
        when(client.findStorage(anyString())).thenReturn(null, new ProxmoxApiClient.StorageConfig(ENTRY, "dir", null, null, null, "iso", null));
        assertEquals(ENTRY + ":iso/" + NAME, isos.volume(iso(RELATIVE)));
    }

    @Test
    public void anEntryThatIsNotActiveOnTheNodeFailsWithoutAnySshCommand() {
        when(client.getStorageStatus(eq(NODE), anyString())).thenReturn(new ProxmoxApiClient.StorageStatus(false, true, 0L, 0L, 0L));

        refused(() -> isos.volume(iso(RELATIVE)), "not active on node pve1");
        assertTrue(link.commands.isEmpty());
        assertEquals(ProxmoxIsos.ENTRY_ACTIVATION_ATTEMPTS, pauses);
    }

    @Test
    public void aStoreThatCannotBeMountedIsReportedWithTheReasonAndTheAdviceAndNothingIsBound() {
        replies.put("mount -t nfs", new ExecResult(32, "", "mount.nfs: access denied by server"));

        refused(() -> isos.volume(iso(RELATIVE)), "access denied by server", "Detach the ISO", RELATIVE);
        assertFalse(ran("mount --bind"));
    }

    @Test
    public void anIsoFileThatIsNotOnTheStoreIsReported() {
        replies.put("test -f '/mnt/css-tmp-", new ExecResult(1, "", ""));

        refused(() -> isos.volume(iso(RELATIVE)), "does not exist on the secondary store");
        assertFalse(ran("mount --bind"));
    }

    @Test
    public void aBindThatFailsOrCannotBeReadIsRemovedAgainAndReported() {
        replies.put("mount --bind", new ExecResult(32, "", "mount: wrong fs type"));
        refused(() -> isos.volume(iso(RELATIVE)), "wrong fs type", "Detach the ISO");
        assertTrue(ran("umount '" + DIRECTORY + "/template/iso/" + NAME + "'") && ran("rm -f '" + DIRECTORY + "/template/iso/" + NAME + "'"));

        link.commands.clear();
        replies.clear();
        replies.put("&& test -s '", new ExecResult(1, "", ""));
        refused(() -> isos.volume(iso(RELATIVE)), "cannot be read");
        assertTrue(ran("rm -f '" + DIRECTORY + "/template/iso/" + NAME + "'"));
    }

    @Test
    public void withoutAnSshLoginTheReasonSaysSoAndNothingIsChanged() {
        ProxmoxIsos without = new ProxmoxIsos(() -> client, NODE, () -> {
            throw new ProxmoxSshException("Proxmox host x has no SSH login");
        }, new ProxmoxSecondaryMounts(() -> ProxmoxSecondaryMounts.DEFAULT_OPTIONS), () -> DIRECTORY, millis -> { });

        refused(() -> without.volume(iso(RELATIVE)), "no SSH login", "Detach the ISO");
    }

    @Test
    public void anIsoThatCannotBeUsedIsRefusedBeforeAnythingHappens() {
        refused(() -> isos.volume(iso(RELATIVE.replace(".iso", ".properties"))), ".iso or .img");
        refused(() -> isos.volume(iso("template/../../etc/x.iso")), "Cannot find the ISO file");
        refused(() -> isos.volume(iso("a b/c.iso")), "relative path");
        refused(() -> isos.volume(iso("x;id.iso")), "relative path");
        refused(() -> isos.volume(iso(null)), "Cannot find the ISO file");
        TemplateObjectTO onPrimary = mock(TemplateObjectTO.class);
        when(onPrimary.getDataStore()).thenReturn(mock(PrimaryDataStoreTO.class));
        refused(() -> isos.volume(onPrimary), "NFS secondary");
        assertTrue(link.commands.isEmpty());
        verify(client, never()).createSharedIsoStorage(anyString(), anyString());
    }

    @Test
    public void aDirectoryThatIsNotAnAbsolutePathOfSafeCharactersIsRefused() {
        for (String bad : new String[] {"", "relative/dir", "/a b", "/a;reboot", "/a/../b", "/a/./b", "/a/..", "/"}) {
            isoPath = bad;
            refused(() -> isos.volume(iso(RELATIVE)), "proxmox.iso.path");
        }
        isoPath = DIRECTORY + "/";
        assertEquals(ENTRY + ":iso/" + NAME, isos.volume(iso(RELATIVE)));
        assertTrue(link.commandsWith("mount --bind").get(0).contains("'" + DIRECTORY + "/template/iso/" + NAME + "'"));
    }

    @Test
    public void theBindsThatNoConfigurationOfTheNodeNamesAreRemovedBeforeEveryBindExceptTheOnesJustMade() {
        isos.volume(iso(RELATIVE));
        isos.volume(iso(RELATIVE));

        assertEquals(2, link.commandsWith("for t in $(awk").size());
        String first = link.commandsWith("for t in $(awk").get(0);
        assertTrue(first, first.contains("'" + DIRECTORY + "/template/iso/'") && first.contains("'/etc/pve/nodes/pve1/qemu-server/'*.conf"));
        assertTrue(first, first.contains("cs-*.iso|cs-*.img") && first.contains(NAME + ") continue;;"));
        assertTrue(link.commands.indexOf(first) < link.commands.indexOf(link.commandsWith("mount --bind").get(0)));
    }

    @Test
    public void aFailureOfTheSweepIsNotFatal() {
        replies.put("for t in $(awk", new ExecResult(1, "", "awk: error"));

        assertEquals(ENTRY + ":iso/" + NAME, isos.volume(iso(RELATIVE)));
    }

    @Test
    public void theBindIsRemovedWhenNoVmConfigurationNamesTheVolume() {
        isos.release(iso(RELATIVE));

        String release = link.commandsWith("grep -lF").get(0);
        String target = DIRECTORY + "/template/iso/" + NAME;
        assertTrue(release, release.contains("grep -lF -- '" + ENTRY + ":iso/" + NAME + "' '/etc/pve/nodes/pve1/qemu-server/'*.conf"));
        assertTrue(release, release.contains("then exit 0; fi") && release.contains("umount '" + target + "'") && release.contains("rm -f '" + target + "'"));
        assertTrue(release, release.contains("/proc/mounts") && !release.contains("mountpoint"));
    }

    @Test
    public void filesThatAVmLeftOrThatNoStartListsAreReleasedOneByOneAndOddNamesAreSkipped() {
        isos.releaseFiles(java.util.Arrays.asList(NAME, "cs-2.img", "x;reboot.iso"));

        assertEquals(1, logins);
        assertEquals(2, link.commandsWith("grep -lF").size());
        assertFalse(ran("x;reboot"));
        isos.releaseFiles(java.util.Collections.emptyList());
        assertEquals(1, logins);
    }

    private void theClusterIs(ProxmoxApiClient.NodeInfo... nodes) {
        org.mockito.Mockito.doReturn(java.util.Arrays.asList(nodes)).when(client).getClusterNodes(null);
    }

    @Test
    public void afterADeleteTheBindIsRemovedOnEveryOtherOnlineNodeOverTheNodeToNodeSsh() {
        theClusterIs(new ProxmoxApiClient.NodeInfo(NODE, "10.0.0.1", true), new ProxmoxApiClient.NodeInfo("pve2", "10.0.0.2", true),
                new ProxmoxApiClient.NodeInfo("pve3", "10.0.0.3", false), new ProxmoxApiClient.NodeInfo("pve4", "10.0.0.4", true));

        isos.releaseFilesOnOtherNodes(java.util.Collections.singletonList(NAME));

        assertEquals(1, logins);
        assertEquals(2, link.commandsWith("ssh -o BatchMode=yes").size());
        String onPve2 = link.commandsWith("root@10.0.0.2").get(0);
        assertTrue(onPve2, onPve2.contains("ConnectTimeout=10") && onPve2.contains("-o HostKeyAlias=pve2 root@10.0.0.2") && onPve2.contains("/etc/pve/nodes/pve2/qemu-server/") && onPve2.contains("umount"));
        assertTrue(ran("root@10.0.0.4") && ran("/etc/pve/nodes/pve4/qemu-server/"));
        assertFalse(ran("root@10.0.0.3"));
        assertFalse(ran("root@10.0.0.1"));
    }

    @Test
    public void aNodeThatCannotBeReachedOrHasAnOddAddressDoesNotStopTheRemovalOnTheOthers() {
        theClusterIs(new ProxmoxApiClient.NodeInfo("pve2", "10.0.0.2", true), new ProxmoxApiClient.NodeInfo("pve4", "10.0.0.4;reboot", true),
                new ProxmoxApiClient.NodeInfo("pve5", "10.0.0.5", true));
        replies.put("root@10.0.0.2", new ExecResult(255, "", "ssh: connect to host 10.0.0.2 port 22: Connection timed out"));

        isos.releaseFilesOnOtherNodes(java.util.Arrays.asList(NAME, "x;reboot.iso"));

        assertTrue(ran("root@10.0.0.2") && ran("root@10.0.0.5"));
        assertFalse(ran("reboot"));
        assertEquals(2, link.commandsWith("ssh -o BatchMode=yes").size());
    }

    @Test
    public void withoutANodeListOrALoginTheRemovalOnOtherNodesIsOnlyLogged() {
        when(client.getClusterNodes(null)).thenThrow(new ProxmoxApiException("API down"));
        isos.releaseFilesOnOtherNodes(java.util.Collections.singletonList(NAME));
        assertEquals(0, logins);

        theClusterIs(new ProxmoxApiClient.NodeInfo("pve2", "10.0.0.2", true));
        isos.releaseFilesOnOtherNodes(java.util.Collections.emptyList());
        assertEquals(0, logins);
    }

    @Test
    public void theTimedSweepRemovesTheBindsNoConfigurationOfTheNodeNamesAndNeverFails() {
        isos.sweepUnused();

        assertEquals(1, logins);
        String sweep = link.commandsWith("for t in $(awk").get(0);
        assertTrue(sweep, sweep.contains("'" + DIRECTORY + "/template/iso/'") && sweep.contains("'/etc/pve/nodes/pve1/qemu-server/'*.conf") && sweep.contains("umount -l"));
        assertFalse(ran("mount --bind"));

        replies.put("for t in $(awk", new ExecResult(1, "", "awk: error"));
        isos.sweepUnused();
        ProxmoxIsos without = new ProxmoxIsos(() -> client, NODE, () -> {
            throw new ProxmoxSshException("no SSH login");
        }, new ProxmoxSecondaryMounts(() -> ProxmoxSecondaryMounts.DEFAULT_OPTIONS), () -> DIRECTORY, millis -> { });
        without.sweepUnused();
        assertEquals(2, logins);
    }

    @Test
    public void aReleaseThatCannotBeDoneIsOnlyLogged() {
        replies.put("grep -lF", new ExecResult(1, "", "umount: busy"));
        isos.release(iso(RELATIVE));

        ProxmoxIsos without = new ProxmoxIsos(() -> client, NODE, () -> {
            throw new ProxmoxSshException("no SSH login");
        }, new ProxmoxSecondaryMounts(() -> ProxmoxSecondaryMounts.DEFAULT_OPTIONS), () -> DIRECTORY, millis -> { });
        without.release(iso(RELATIVE));
        isos.release(iso("../x.iso"));
        assertEquals(1, logins);
        verify(client, times(0)).createSharedIsoStorage(anyString(), anyString());
    }
}
