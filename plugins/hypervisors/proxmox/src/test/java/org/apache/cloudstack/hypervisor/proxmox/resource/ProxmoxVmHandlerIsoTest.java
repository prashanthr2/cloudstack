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
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.apache.cloudstack.hypervisor.proxmox.client.ProxmoxApiClient;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ExecResult;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ProxmoxSsh;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ScriptedSshLink;
import org.apache.cloudstack.hypervisor.proxmox.ssh.SshTarget;
import org.apache.cloudstack.storage.command.AttachCommand;
import org.apache.cloudstack.storage.command.CreateObjectAnswer;
import org.apache.cloudstack.storage.command.CreateObjectCommand;
import org.apache.cloudstack.storage.command.DettachCommand;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import org.apache.cloudstack.storage.to.TemplateObjectTO;
import org.apache.cloudstack.storage.to.VolumeObjectTO;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.PrepareForMigrationCommand;
import com.cloud.agent.api.StartCommand;
import com.cloud.agent.api.UnsupportedAnswer;
import com.cloud.agent.api.to.DiskTO;
import com.cloud.agent.api.to.NfsTO;
import com.cloud.agent.api.to.VirtualMachineTO;
import com.cloud.storage.Volume;
import com.cloud.template.VirtualMachineTemplate.BootloaderType;

/** ISOs (attach, detach, the drives at start) and the blank root volume of a VM deployed from an ISO. */
public class ProxmoxVmHandlerIsoTest {
    private static final String NODE = "pve1";
    private static final String VM = "i-2-10-VM";
    private static final String FOLDER = "template/tmpl/2/211";
    private static final String FILE = "211-2-654b5686.iso";
    private static final String ISO_DIRECTORY = "/var/lib/cloudstack-iso";
    private static final String RELATIVE = FOLDER + "/" + FILE;
    private static final String ISO_ENTRY = ProxmoxStorageNames.isoSharedStorageId(ISO_DIRECTORY);
    private static final String ISO_NAME = ProxmoxIsos.fileName("3|10.0.32.4|/acs/secondary|" + RELATIVE, RELATIVE);
    private static final String ISO_VOLUME = ISO_ENTRY + ":iso/" + ISO_NAME;
    private static final String POOL = "cs-7fd5565c-6c1e-3032-81ec-d404812915ab";
    private static final long GIB = 1024L * 1024 * 1024;

    private ProxmoxApiClient client;
    private ProxmoxVmHandler handler;
    private ScriptedSshLink link;

    @Before
    public void setUp() {
        client = mock(ProxmoxApiClient.class);
        link = new ScriptedSshLink();
        handler = new ProxmoxVmHandler(() -> client, NODE, "10.0.32.198", 8006, () -> "x", millis -> { }, () -> 600);
        handler.setIsos(new ProxmoxIsos(() -> client, NODE, () -> ProxmoxSsh.open(new SshTarget("10.0.0.1", 22, "root", null, "pw", null), () -> link),
                new ProxmoxSecondaryMounts(() -> ProxmoxSecondaryMounts.DEFAULT_OPTIONS), () -> ISO_DIRECTORY, millis -> { }));
        storageBehavesLikeProxmox();
    }

    private boolean ran(String text) {
        return !link.commandsWith(text).isEmpty();
    }

    private static ProxmoxApiClient.StorageConfig aStorage(String id) {
        return new ProxmoxApiClient.StorageConfig(id, "dir", null, null, null, "iso", null);
    }

    /** Proxmox as far as entries go: one that was created is found afterwards and is active on the node. */
    private void storageBehavesLikeProxmox() {
        Set<String> created = new HashSet<>();
        when(client.findStorage(anyString())).thenAnswer(invocation -> created.contains(invocation.<String>getArgument(0))
                ? aStorage(invocation.getArgument(0)) : null);
        doAnswer(invocation -> created.add(invocation.getArgument(0))).when(client).createSharedIsoStorage(anyString(), anyString());
        when(client.getStorageStatus(eq(NODE), anyString())).thenReturn(new ProxmoxApiClient.StorageStatus(true, true, 1L, 1L, 1L));
    }

    private static TemplateObjectTO iso(String path) {
        NfsTO store = mock(NfsTO.class);
        when(store.getUrl()).thenReturn("nfs://10.0.32.4/acs/secondary");
        when(store.getNfsVersion()).thenReturn("3");
        TemplateObjectTO iso = mock(TemplateObjectTO.class);
        when(iso.getDataStore()).thenReturn(store);
        when(iso.getPath()).thenReturn(path);
        return iso;
    }

    private static DiskTO isoDisk(TemplateObjectTO iso, long slot) {
        return new DiskTO(iso, slot, null, Volume.Type.ISO);
    }

    private void theVmIs(String state, Map<String, String> runningConfig) {
        when(client.findVmByName(VM)).thenReturn(new ProxmoxApiClient.VmLocation(9204, VM, NODE, state));
        when(client.getRunningVmConfig(NODE, 9204L)).thenReturn(runningConfig);
        when(client.getVmConfig(NODE, 9204L)).thenReturn(runningConfig);
    }

    private static Map<String, String> config(String... keyValues) {
        Map<String, String> config = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            config.put(keyValues[i], keyValues[i + 1]);
        }
        return config;
    }

    @Test
    public void anIsoIsPutInTheDriveOfItsSlotAfterItsFileWasBoundFromTheStoreIntoTheSharedEntry() {
        theVmIs("running", config("ide2", "none,media=cdrom"));

        Answer answer = handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM));

        assertTrue(answer.getDetails(), answer.getResult());
        verify(client).createSharedIsoStorage(ISO_ENTRY, ISO_DIRECTORY);
        assertTrue(link.commands.toString(), ran("mount --bind '/mnt/css-tmp-"));
        assertTrue(link.commands.toString(), ran(ISO_DIRECTORY + "/template/iso/" + ISO_NAME));
        verify(client).updateVmConfig(NODE, 9204L, Collections.singletonMap("ide2", ISO_VOLUME + ",media=cdrom"));
    }

    @Test
    public void theSecondSlotIsTheSecondDriveAndAnotherAttachOfTheSameIsoCreatesNoEntry() {
        theVmIs("running", config("ide2", "none,media=cdrom", "ide3", "none,media=cdrom"));
        assertTrue(handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());

        assertTrue(handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 4), VM)).getResult());

        verify(client).updateVmConfig(NODE, 9204L, Collections.singletonMap("ide3", ISO_VOLUME + ",media=cdrom"));
        verify(client, times(1)).createSharedIsoStorage(anyString(), anyString());
    }

    @Test
    public void anIsoWhoseBindCannotBeMadeFailsTheAttachWithTheReasonAndTheAdviceAndChangesNothing() {
        theVmIs("running", config("ide2", "none,media=cdrom"));
        link.answers = command -> command.contains("mount -t nfs") ? new ExecResult(32, "", "mount.nfs: access denied by server") : new ExecResult(0, "", "");

        Answer answer = handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM));

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("access denied by server"));
        assertTrue(answer.getDetails(), answer.getDetails().contains("Detach the ISO"));
        verify(client, never()).updateVmConfig(anyString(), anyLong(), anyMap());
    }

    @Test
    public void withoutTheSshLoginAnIsoCannotBeMadeAvailableAndTheReasonSaysSo() {
        ProxmoxVmHandler without = new ProxmoxVmHandler(() -> client, NODE, "10.0.32.198", 8006, () -> "x", millis -> { }, () -> 600);
        theVmIs("running", config("ide2", "none,media=cdrom"));

        Answer answer = without.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM));

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("no SSH login"));
    }

    @Test
    public void aRunningVmWithoutTheDriveIsToldToRestartAndNothingIsChanged() {
        // Proxmox keeps a drive added to a running VM pending, and answers 200: it must not be tried
        theVmIs("running", config("scsi0", "x"));

        Answer answer = handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM));

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("stop and start"));
        verify(client, never()).updateVmConfig(anyString(), anyLong(), anyMap());
    }

    @Test
    public void aStoppedVmGetsTheDriveEvenIfItHadNone() {
        theVmIs("stopped", config("scsi0", "x"));

        assertTrue(handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());
        verify(client).updateVmConfig(NODE, 9204L, Collections.singletonMap("ide2", ISO_VOLUME + ",media=cdrom"));
    }

    @Test
    public void anIsoThatCannotBeUsedFailsWithAReason() {
        theVmIs("running", config("ide2", "none,media=cdrom"));

        Answer wrongSlot = handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 9), VM));
        assertFalse(wrongSlot.getResult());
        assertTrue(wrongSlot.getDetails(), wrongSlot.getDetails().contains("CD-ROM slot 9"));

        Answer wrongName = handler.attachIso(new AttachCommand(isoDisk(iso(FOLDER + "/template.properties"), 3), VM));
        assertFalse(wrongName.getResult());
        assertTrue(wrongName.getDetails(), wrongName.getDetails().contains(".iso"));

        Answer leavesTheStore = handler.attachIso(new AttachCommand(isoDisk(iso("../" + FILE), 3), VM));
        assertFalse(leavesTheStore.getResult());

        TemplateObjectTO onPrimary = mock(TemplateObjectTO.class);
        when(onPrimary.getDataStore()).thenReturn(mock(PrimaryDataStoreTO.class));
        Answer notNfs = handler.attachIso(new AttachCommand(isoDisk(onPrimary, 3), VM));
        assertFalse(notNfs.getResult());
        assertTrue(notNfs.getDetails(), notNfs.getDetails().contains("NFS secondary"));
        verify(client, never()).updateVmConfig(anyString(), anyLong(), anyMap());
    }

    @Test
    public void aVmProxmoxDoesNotKnowCannotTakeAnIso() {
        assertFalse(handler.attachIso(new AttachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());
    }

    @Test
    public void aDataVolumeIsStillUnsupported() {
        DiskTO data = new DiskTO(mock(VolumeObjectTO.class), 1L, null, Volume.Type.DATADISK);

        assertTrue(handler.attachIso(new AttachCommand(data, VM)) instanceof UnsupportedAnswer);
        assertTrue(handler.detachIso(new DettachCommand(data, VM)) instanceof UnsupportedAnswer);
    }

    @Test
    public void detachingEjectsTheDiscAndKeepsTheDrive() {
        theVmIs("running", config("ide2", ISO_VOLUME + ",media=cdrom,size=350K"));

        Answer answer = handler.detachIso(new DettachCommand(isoDisk(iso(RELATIVE), 3), VM));

        assertTrue(answer.getDetails(), answer.getResult());
        verify(client).updateVmConfig(NODE, 9204L, Collections.singletonMap("ide2", "none,media=cdrom"));
        // the bind goes unless a VM configuration of the cluster still names the volume
        String release = link.commandsWith("grep -lF").get(0);
        assertTrue(release, release.contains(ISO_VOLUME) && release.contains("umount '" + ISO_DIRECTORY + "/template/iso/" + ISO_NAME + "'"));
    }

    @Test
    public void aFailureToRemoveTheBindDoesNotFailTheDetach() {
        theVmIs("running", config("ide2", ISO_VOLUME + ",media=cdrom,size=350K"));
        link.answers = command -> command.contains("grep -lF") ? new ExecResult(1, "", "umount: busy") : new ExecResult(0, "", "");

        assertTrue(handler.detachIso(new DettachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());
    }

    @Test
    public void detachingAnEmptyDriveOrAnotherIsoOrAGoneVmIsASuccessWithoutAChange() {
        theVmIs("running", config("ide2", "none,media=cdrom"));
        assertTrue(handler.detachIso(new DettachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());

        theVmIs("running", config("ide2", ISO_ENTRY + ":iso/other.iso,media=cdrom,size=1M"));
        assertTrue(handler.detachIso(new DettachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());

        when(client.findVmByName(VM)).thenReturn(null);
        assertTrue(handler.detachIso(new DettachCommand(isoDisk(iso(RELATIVE), 3), VM)).getResult());
        verify(client, never()).updateVmConfig(anyString(), anyLong(), anyMap());
    }

    private StartCommand startWithIsos(BootloaderType bootloader, DiskTO... isos) {
        VolumeObjectTO volume = mock(VolumeObjectTO.class);
        when(volume.getPath()).thenReturn("9204/vm-9204-disk-0.qcow2");
        DiskTO root = mock(DiskTO.class);
        when(root.getType()).thenReturn(Volume.Type.ROOT);
        when(root.getData()).thenReturn(volume);
        DiskTO[] disks = new DiskTO[isos.length + 1];
        disks[0] = root;
        System.arraycopy(isos, 0, disks, 1, isos.length);
        VirtualMachineTO vm = mock(VirtualMachineTO.class);
        when(vm.getName()).thenReturn(VM);
        when(vm.getCpus()).thenReturn(1);
        when(vm.getMaxRam()).thenReturn(GIB);
        when(vm.getDisks()).thenReturn(disks);
        when(vm.getBootloader()).thenReturn(bootloader);
        StartCommand cmd = mock(StartCommand.class);
        when(cmd.getVirtualMachine()).thenReturn(vm);
        when(client.findVm(9204L)).thenReturn(new ProxmoxApiClient.VmLocation(9204, VM, NODE, "stopped"));
        when(client.startVm(NODE, 9204L)).thenReturn("UPID:pve1:1:2:3:qmstart:9204:u:");
        when(client.getVmStatus(NODE, 9204L)).thenReturn("stopped", "running");
        return cmd;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> startOptions() {
        ArgumentCaptor<Map<String, String>> options = ArgumentCaptor.forClass(Map.class);
        verify(client).updateVmConfig(eq(NODE), eq(9204L), options.capture());
        return options.getValue();
    }

    @Test
    public void everyCdromSlotOfTheStartCommandBecomesADriveAndABootableIsoIsBootedFirst() {
        TemplateObjectTO empty = mock(TemplateObjectTO.class);
        StartCommand cmd = startWithIsos(BootloaderType.CD, isoDisk(iso(RELATIVE), 3), isoDisk(empty, 4));

        Answer answer = handler.start(cmd);

        assertTrue(answer.getDetails(), answer.getResult());
        Map<String, String> options = startOptions();
        assertEquals(ISO_VOLUME + ",media=cdrom", options.get("ide2"));
        assertEquals("none,media=cdrom", options.get("ide3"));
        assertEquals("order=ide2;scsi0", options.get("boot"));
    }

    @Test
    public void anEmptySlotListedAfterTheConfigDriveDoesNotReplaceIt() {
        TemplateObjectTO empty = mock(TemplateObjectTO.class);
        StartCommand cmd = startWithIsos(null, isoDisk(iso(RELATIVE), 4), isoDisk(empty, 3), isoDisk(empty, 4));

        assertTrue(handler.start(cmd).getResult());
        Map<String, String> options = startOptions();
        assertEquals("none,media=cdrom", options.get("ide2"));
        assertEquals(ISO_VOLUME + ",media=cdrom", options.get("ide3"));
    }

    @Test
    public void withoutABootableIsoTheVmBootsFromItsDisk() {
        StartCommand cmd = startWithIsos(null, isoDisk(iso(RELATIVE), 3));

        assertTrue(handler.start(cmd).getResult());
        Map<String, String> options = startOptions();
        assertEquals("order=scsi0", options.get("boot"));
        assertEquals(ISO_VOLUME + ",media=cdrom", options.get("ide2"));
    }

    @Test
    public void aDriveThatHoldsADetachedIsoFromAnEarlierStartIsEmptied() {
        StartCommand cmd = startWithIsos(null, isoDisk(mock(TemplateObjectTO.class), 3));
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config("ide2", ISO_VOLUME + ",media=cdrom", "ide3", ISO_VOLUME + ",media=cdrom", "scsi0", "x"));

        assertTrue(handler.start(cmd).getResult());
        Map<String, String> options = startOptions();
        assertEquals("none,media=cdrom", options.get("ide2"));
        assertEquals("none,media=cdrom", options.get("ide3"));
        assertFalse(options.containsKey("scsi0"));
    }

    @Test
    public void anIsoWhoseBindCannotBeMadeFailsTheStartWithTheReasonAndTheAdvice() {
        StartCommand cmd = startWithIsos(null, isoDisk(iso(RELATIVE), 3));
        link.answers = command -> command.contains("mount --bind") ? new ExecResult(32, "", "mount: wrong fs type") : new ExecResult(0, "", "");

        Answer answer = handler.start(cmd);

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("wrong fs type") && answer.getDetails().contains("Detach the ISO"));
        verify(client, never()).startVm(anyString(), anyLong());
    }

    @Test
    public void theBindIsMadeBeforeTheDrivesAreWrittenSoAStartAfterANodeRebootWorks() {
        StartCommand cmd = startWithIsos(null, isoDisk(iso(RELATIVE), 3));

        assertTrue(handler.start(cmd).getResult());

        assertTrue(link.commands.toString(), ran("mount --bind"));
        assertEquals(ISO_VOLUME + ",media=cdrom", startOptions().get("ide2"));
    }

    @Test
    public void anIsoThatCannotBeUsedFailsTheStartWithTheReason() {
        StartCommand cmd = startWithIsos(null, isoDisk(iso(FOLDER + "/template.properties"), 3));

        Answer answer = handler.start(cmd);

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains(".iso"));
        verify(client, never()).startVm(anyString(), anyLong());
    }

    private PrepareForMigrationCommand prepareWithIsos(DiskTO... isos) {
        StartCommand start = startWithIsos(null, isos);
        VirtualMachineTO machine = start.getVirtualMachine();
        PrepareForMigrationCommand cmd = mock(PrepareForMigrationCommand.class);
        when(cmd.getVirtualMachine()).thenReturn(machine);
        when(client.getClusterNodes(null)).thenReturn(java.util.Arrays.asList(new ProxmoxApiClient.NodeInfo(NODE, "10.0.32.198", true),
                new ProxmoxApiClient.NodeInfo("pve2", "10.0.32.199", true)));
        when(client.findVmByName(VM)).thenReturn(new ProxmoxApiClient.VmLocation(9204, VM, "pve2", "running"));
        when(client.getMigrationProblems("pve2", 9204L, NODE)).thenReturn(Collections.emptyList());
        return cmd;
    }

    @Test
    public void aStartThatNoLongerListsAnIsoRemovesItsBindFromTheNode() {
        StartCommand cmd = startWithIsos(null, isoDisk(mock(TemplateObjectTO.class), 3));
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config("ide2", ISO_VOLUME + ",media=cdrom", "scsi0", "x"));

        assertTrue(handler.start(cmd).getResult());

        String release = link.commandsWith("grep -lF").get(0);
        assertTrue(release, release.contains(ISO_VOLUME) && release.contains("'/etc/pve/nodes/pve1/qemu-server/'*.conf"));
        assertTrue(release, release.contains("umount '" + ISO_DIRECTORY + "/template/iso/" + ISO_NAME + "'"));
    }

    @Test
    public void aDeletedVmOnThisNodeTakesItsIsoBindsAway() {
        when(client.findVm(9204L)).thenReturn(new ProxmoxApiClient.VmLocation(9204, VM, NODE, "stopped"));
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config("ide2", ISO_VOLUME + ",media=cdrom"));
        when(client.destroyVm(NODE, 9204L)).thenReturn("UPID:destroy");
        VolumeObjectTO volume = mock(VolumeObjectTO.class);
        when(volume.getPath()).thenReturn("9204/vm-9204-disk-0.qcow2");
        when(volume.getVolumeType()).thenReturn(Volume.Type.ROOT);

        assertTrue(handler.delete(new org.apache.cloudstack.storage.command.DeleteCommand(volume)).getResult());

        assertTrue(link.commands.toString(), ran("umount '" + ISO_DIRECTORY + "/template/iso/" + ISO_NAME + "'"));
    }

    @Test
    public void aDeletedVmOnAnotherNodeTakesItsIsoBindsAwayOnThisNodeAndOverTheNodeToNodeSshOnTheOthers() {
        when(client.getClusterNodes(null)).thenReturn(java.util.Arrays.asList(new ProxmoxApiClient.NodeInfo(NODE, "10.0.32.198", true),
                new ProxmoxApiClient.NodeInfo("pve2", "10.0.32.199", true)));
        when(client.findVm(9204L)).thenReturn(new ProxmoxApiClient.VmLocation(9204, VM, "pve2", "stopped"));
        when(client.getVmConfig("pve2", 9204L)).thenReturn(config("ide3", ISO_VOLUME + ",media=cdrom"));
        when(client.destroyVm("pve2", 9204L)).thenReturn("UPID:destroy");
        VolumeObjectTO volume = mock(VolumeObjectTO.class);
        when(volume.getPath()).thenReturn("9204/vm-9204-disk-0.qcow2");
        when(volume.getVolumeType()).thenReturn(Volume.Type.ROOT);

        assertTrue(handler.delete(new org.apache.cloudstack.storage.command.DeleteCommand(volume)).getResult());

        assertTrue(link.commands.toString(), ran("umount '" + ISO_DIRECTORY + "/template/iso/" + ISO_NAME + "'"));
        assertTrue(link.commands.toString(), ran("root@10.0.32.199") && ran("/etc/pve/nodes/pve2/qemu-server/"));
        assertFalse(link.commands.toString(), ran("root@10.0.32.198"));
    }

    @Test
    public void aVmThatMovedAwayFromThisNodeLeavesNoIsoBindsBehind() {
        when(client.getClusterNodes(null)).thenReturn(Collections.singletonList(new ProxmoxApiClient.NodeInfo("pve2", "10.0.32.199", true)));
        theVmIs("running", config("ide2", ISO_VOLUME + ",media=cdrom"));
        when(client.migrateRunningVm(NODE, 9204L, "pve2")).thenReturn("UPID:m");
        when(client.findVm(9204L)).thenReturn(new ProxmoxApiClient.VmLocation(9204, VM, "pve2", "running"));
        when(client.getVmStatus("pve2", 9204L)).thenReturn("running");
        com.cloud.agent.api.MigrateCommand cmd = mock(com.cloud.agent.api.MigrateCommand.class);
        when(cmd.getVmName()).thenReturn(VM);
        when(cmd.getDestinationIp()).thenReturn("10.0.32.199");

        assertTrue(handler.migrate(cmd).getResult());

        assertTrue(link.commands.toString(), ran("umount '" + ISO_DIRECTORY + "/template/iso/" + ISO_NAME + "'"));
    }

    @Test
    public void theDestinationBindsTheIsosOfTheVmBeforeTheVmMovesThere() {
        Answer answer = handler.prepareForMigration(prepareWithIsos(isoDisk(iso(RELATIVE), 3)));

        assertTrue(answer.getDetails(), answer.getResult());
        assertTrue(link.commands.toString(), ran("mount --bind"));
        verify(client).createSharedIsoStorage(ISO_ENTRY, ISO_DIRECTORY);
    }

    @Test
    public void aVmWhoseIsoCannotBeBoundOnTheDestinationIsNotMoved() {
        link.answers = command -> command.contains("mount -t nfs") ? new ExecResult(32, "", "mount.nfs: Connection timed out") : new ExecResult(0, "", "");

        Answer answer = handler.prepareForMigration(prepareWithIsos(isoDisk(iso(RELATIVE), 3)));

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("cannot move to Proxmox node pve1") && answer.getDetails().contains("Connection timed out"));
        verify(client, never()).getMigrationProblems(anyString(), anyLong(), anyString());
    }

    @Test
    public void anEmptyDriveNeedsNoBindOnTheDestination() {
        Answer answer = handler.prepareForMigration(prepareWithIsos(isoDisk(mock(TemplateObjectTO.class), 3)));

        assertTrue(answer.getDetails(), answer.getResult());
        assertTrue(link.commands.isEmpty());
    }

    private CreateObjectCommand blankRootVolume(Long size, Volume.Type type) {
        PrimaryDataStoreTO pool = mock(PrimaryDataStoreTO.class);
        when(pool.getUuid()).thenReturn("7fd5565c-6c1e-3032-81ec-d404812915ab");
        VolumeObjectTO volume = mock(VolumeObjectTO.class);
        when(volume.getVolumeType()).thenReturn(type);
        when(volume.getSize()).thenReturn(size);
        when(volume.getDataStore()).thenReturn(pool);
        when(volume.getVmName()).thenReturn(VM);
        return new CreateObjectCommand(volume);
    }

    @Test
    public void aBlankRootVolumeIsAVmWithAnEmptyDiskRoundedUpToWholeGibAndHasTheSamePathFormAsAnyOther() {
        when(client.nextVmId()).thenReturn(9204L);
        when(client.createVm(eq(NODE), eq(9204L), anyMap())).thenReturn("UPID:pve1:1:2:3:qmcreate:9204:u:");
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config("scsi0", POOL + ":9204/vm-9204-disk-0.qcow2,size=6G"));

        Answer answer = handler.createObject(blankRootVolume(5 * GIB + 1, Volume.Type.ROOT));

        assertTrue(answer.getDetails(), answer.getResult());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> params = ArgumentCaptor.forClass(Map.class);
        verify(client).createVm(eq(NODE), eq(9204L), params.capture());
        assertEquals(POOL + ":6,format=qcow2", params.getValue().get("scsi0"));
        assertEquals(VM, params.getValue().get("name"));
        VolumeObjectTO created = (VolumeObjectTO) ((CreateObjectAnswer) answer).getData();
        assertEquals("9204/vm-9204-disk-0.qcow2", created.getPath());
        assertEquals(Long.valueOf(6 * GIB), created.getSize());
        verify(client, never()).resizeDisk(anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    public void onlyRootAndDataVolumesWithASizeAreCreated() {
        assertTrue(handler.createObject(blankRootVolume(GIB, Volume.Type.UNKNOWN)) instanceof UnsupportedAnswer);

        Answer noSize = handler.createObject(blankRootVolume(null, Volume.Type.ROOT));
        assertFalse(noSize.getResult());
    }

    private static final String ROOT_VOLUME = POOL + ":9204/vm-9204-disk-0.qcow2";

    private StartCommand startWithController(String controller, String currentRootDrive) {
        StartCommand cmd = startWithIsos(null);
        VirtualMachineTO vm = cmd.getVirtualMachine();
        if (controller != null) {
            when(vm.getDetails()).thenReturn(Collections.singletonMap("rootDiskController", controller));
        }
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config(currentRootDrive, ROOT_VOLUME + ",size=8G"));
        return cmd;
    }

    @Test
    public void aGuestWithoutVirtioHasItsRootDiskMovedToSataInOneCallAndBootsFromThere() {
        assertTrue(handler.start(startWithController("sata", "scsi0")).getResult());

        Map<String, String> options = startOptions();
        assertEquals("scsi0", options.get("delete"));
        assertEquals(ROOT_VOLUME, options.get("sata0"));
        assertEquals("order=sata0", options.get("boot"));
    }

    @Test
    public void theDefaultLeavesTheRootDiskWhereItIs() {
        assertTrue(handler.start(startWithController(null, "scsi0")).getResult());

        Map<String, String> options = startOptions();
        assertFalse(options.containsKey("delete"));
        assertFalse(options.containsKey("sata0"));
        assertEquals("order=scsi0", options.get("boot"));
    }

    @Test
    public void aDiskThatWasMovedBeforeIsMovedBackWhenTheDetailIsRemoved() {
        assertTrue(handler.start(startWithController(null, "sata0")).getResult());

        Map<String, String> options = startOptions();
        assertEquals("sata0", options.get("delete"));
        assertEquals(ROOT_VOLUME, options.get("scsi0"));
    }

    @Test
    public void aBootableIsoIsBootedBeforeTheMovedRootDisk() {
        StartCommand cmd = startWithIsos(BootloaderType.CD, isoDisk(iso(RELATIVE), 3));
        when(cmd.getVirtualMachine().getDetails()).thenReturn(Collections.singletonMap("rootDiskController", "virtio"));
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config("scsi0", ROOT_VOLUME + ",size=8G"));

        assertTrue(handler.start(cmd).getResult());
        assertEquals("order=ide2;virtio0", startOptions().get("boot"));
    }

    @Test
    public void ideAsRootDiskControllerFailsTheStartBeforeAnythingIsChanged() {
        Answer answer = handler.start(startWithController("ide", "scsi0"));

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("CD-ROM drives"));
        verify(client, never()).updateVmConfig(anyString(), anyLong(), anyMap());
        verify(client, never()).startVm(anyString(), anyLong());
    }

    @Test
    public void aRootDiskThatIsNotOnAnyDriveCannotBeMoved() {
        StartCommand cmd = startWithController("sata", "scsi0");
        when(client.getVmConfig(NODE, 9204L)).thenReturn(config("ide2", "none,media=cdrom"));

        Answer answer = handler.start(cmd);

        assertFalse(answer.getResult());
        assertTrue(answer.getDetails(), answer.getDetails().contains("not on a drive"));
    }
}
