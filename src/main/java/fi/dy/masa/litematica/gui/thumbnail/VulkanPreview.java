package fi.dy.masa.litematica.gui.thumbnail;

import java.io.IOException;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.util.shaderc.Shaderc.*;
import fi.dy.masa.litematica.Litematica;

/** Independent compute queue, no access to Minecraft's context or swapchain. */
final class VulkanPreview implements AutoCloseable {
    private VkInstance instance;
    private VkPhysicalDevice physical;
    private VkDevice device;
    private VkQueue queue;
    private VkCommandBuffer cmd;
    private long layout, setLayout, pool, set, pipeline, commands;
    private int family;
    private long maxRange, fence, timestamps, timestampMask;
    private float period;
    private Storage readback;
    record Storage(long buffer,long memory,ByteBuffer mapped) {}

    private static void check(int result) {
        if (result!=VK_SUCCESS) throw new IllegalStateException("Vulkan result "+result);
    }

    VulkanPreview() throws IOException {
        try (var s=MemoryStack.stackPush()) {
            var ptr=s.mallocPointer(1);
            var info=VkInstanceCreateInfo.calloc(s).sType$Default();
            check(vkCreateInstance(info,null,ptr));
            instance=new VkInstance(ptr.get(0),info);
            var count=s.ints(0);
            check(vkEnumeratePhysicalDevices(instance,count,null));
            var devices=s.mallocPointer(count.get(0));
            check(vkEnumeratePhysicalDevices(instance,count,devices));
            var properties=VkPhysicalDeviceProperties.malloc(s);
            int score=0;
            for(int i=0;i<devices.capacity();i++) {
                var candidate=new VkPhysicalDevice(devices.get(i),instance);
                vkGetPhysicalDeviceProperties(candidate,properties);
                int type=properties.deviceType();
                int rank=type==VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU?3:type==VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU?2:
                        type==VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU?1:0;
                if(rank<=score) continue;
                vkGetPhysicalDeviceQueueFamilyProperties(candidate,count,null);
                var families=VkQueueFamilyProperties.malloc(count.get(0),s);
                vkGetPhysicalDeviceQueueFamilyProperties(candidate,count,families);
                for(int j=0;j<families.capacity();j++) if((families.get(j).queueFlags()&VK_QUEUE_COMPUTE_BIT)!=0) {
                    family=j;
                    int valid=families.get(j).timestampValidBits();
                    timestampMask=valid==0?0:(-1L>>>(64-valid));
                    physical=candidate;
                    score=rank;
                    break;
                }
            }
            if(physical==null) throw new IOException("No compute GPU");
            var queues=VkDeviceQueueCreateInfo.calloc(1,s);
            queues.get(0).sType$Default().queueFamilyIndex(family).pQueuePriorities(s.floats(.4f));
            var ci=VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
            check(vkCreateDevice(physical,ci,null,ptr));
            device=new VkDevice(ptr.get(0),physical,ci);
            vkGetDeviceQueue(device,family,0,ptr);
            queue=new VkQueue(ptr.get(0),device);
            var handle=s.mallocLong(1);
            var binding=VkDescriptorSetLayoutBinding.calloc(1,s);
            binding.get(0).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            check(vkCreateDescriptorSetLayout(device,VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                    .pBindings(binding),null,handle));
            setLayout=handle.get(0);
            var range=VkPushConstantRange.calloc(1,s);
            range.get(0).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(48);
            check(vkCreatePipelineLayout(device,VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                    .pSetLayouts(s.longs(setLayout)).pPushConstantRanges(range),null,handle));
            layout=handle.get(0);
            var sizes=VkDescriptorPoolSize.calloc(1,s);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            check(vkCreateDescriptorPool(device,VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                    .maxSets(1).pPoolSizes(sizes),null,handle));
            pool=handle.get(0);
            check(vkAllocateDescriptorSets(device,VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                    .descriptorPool(pool).pSetLayouts(s.longs(setLayout)),handle));
            set=handle.get(0);
            check(vkCreateCommandPool(device,VkCommandPoolCreateInfo.calloc(s).sType$Default()
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),null,handle));
            commands=handle.get(0);
            check(vkAllocateCommandBuffers(device,VkCommandBufferAllocateInfo.calloc(s).sType$Default()
                    .commandPool(commands).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1),ptr));
            cmd=new VkCommandBuffer(ptr.get(0),device);
            compile(s);
            vkGetPhysicalDeviceProperties(physical,properties);
            maxRange=Integer.toUnsignedLong(properties.limits().maxStorageBufferRange());
            check(vkCreateFence(device,VkFenceCreateInfo.calloc(s).sType$Default(),null,handle));
            fence=handle.get(0);
            readback=allocate(PreviewDevice.PIXELS*4,true);
            if (PreviewSamples.PROFILE && timestampMask!=0) {
                period=properties.limits().timestampPeriod();
                check(vkCreateQueryPool(device,VkQueryPoolCreateInfo.calloc(s).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(3),null,handle));
                timestamps=handle.get(0);
            }
            Litematica.LOGGER.info("Preview Vulkan compute ready on {} (max range {})",properties.deviceNameString(),maxRange);
        } catch (IOException | RuntimeException | LinkageError e) {
            close();
            throw e;
        }
    }

    private void compile(MemoryStack s) throws IOException {
        String source;
        try(var input=getClass().getResourceAsStream("/assets/litematica_plus/preview.comp")) {
            if(input==null) throw new IOException("Missing preview shader");
            source=new String(input.readAllBytes(),StandardCharsets.UTF_8)
                    .replace("#define MAX_PIXELS 0", "#define MAX_PIXELS "+PreviewDevice.PIXELS);
        }
        long compiler=shaderc_compiler_initialize(), result=0, module=0;
        if(compiler==0) throw new IOException("No shader compiler");
        try {
            result=shaderc_compile_into_spv(compiler,source,shaderc_compute_shader,"preview.comp","main",0);
            if(result==0) throw new IOException("No shader output");
            if(shaderc_result_get_compilation_status(result)!=shaderc_compilation_status_success)
                throw new IOException(shaderc_result_get_error_message(result));
            var handle=s.mallocLong(1);
            check(vkCreateShaderModule(device,VkShaderModuleCreateInfo.calloc(s).sType$Default()
                    .pCode(shaderc_result_get_bytes(result)),null,handle));
            module=handle.get(0);
            var create=VkComputePipelineCreateInfo.calloc(1,s);
            create.get(0).sType$Default().layout(layout).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module).pName(s.UTF8("main"));
            check(vkCreateComputePipelines(device,0,create,null,handle));
            pipeline=handle.get(0);
        } finally {
            if(module!=0) vkDestroyShaderModule(device,module,null);
            if(result!=0) shaderc_result_release(result);
            shaderc_compiler_release(compiler);
        }
    }

    synchronized Storage allocate(int size) throws IOException { return allocate(size,false); }

    private Storage allocate(int size,boolean staging) throws IOException {
        if (size>maxRange) throw new IOException("Exceeds device storage buffer range");
        long buffer=0,memory=0;
        try(var s=MemoryStack.stackPush()) {
            var handle=s.mallocLong(1);
            check(vkCreateBuffer(device,VkBufferCreateInfo.calloc(s).sType$Default()
                    .size(size).usage(staging ? VK_BUFFER_USAGE_TRANSFER_DST_BIT : VK_BUFFER_USAGE_STORAGE_BUFFER_BIT|VK_BUFFER_USAGE_TRANSFER_SRC_BIT),null,handle));
            buffer=handle.get(0);
            var req=VkMemoryRequirements.malloc(s);
            vkGetBufferMemoryRequirements(device,buffer,req);
            var props=VkPhysicalDeviceMemoryProperties.malloc(s);
            vkGetPhysicalDeviceMemoryProperties(physical,props);
            int flags=VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            int index=-1;
            for(int i=0;i<props.memoryTypeCount();i++) {
                int f=props.memoryTypes(i).propertyFlags();
                if((req.memoryTypeBits()&(1<<i))!=0 && (f&flags)==flags) {
                    index=i;
                    if ((f&(staging ? VK_MEMORY_PROPERTY_HOST_CACHED_BIT : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))!=0) break;
                }
            }
            if(index<0) throw new IOException("No coherent memory");
            check(vkAllocateMemory(device,VkMemoryAllocateInfo.calloc(s).sType$Default()
                    .allocationSize(req.size()).memoryTypeIndex(index),null,handle));
            memory=handle.get(0);
            check(vkBindBufferMemory(device,buffer,memory,0));
            var ptr=s.mallocPointer(1);
            check(vkMapMemory(device,memory,0,size,0,ptr));
            return new Storage(buffer,memory,MemoryUtil.memByteBuffer(ptr.get(0),size));
        } catch(IOException | RuntimeException e) {
            if(buffer!=0) vkDestroyBuffer(device,buffer,null);
            if(memory!=0) vkFreeMemory(device,memory,null);
            throw e;
        }
    }

    synchronized void dispatch(Storage storage,PreviewSamples v,int first,int target,int mip) {
        try(var s=MemoryStack.stackPush()) {
            var info=VkDescriptorBufferInfo.calloc(1,s);
            info.get(0).buffer(storage.buffer).range(storage.mapped.capacity());
            var write=VkWriteDescriptorSet.calloc(1,s);
            write.get(0).sType$Default().dstSet(set).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).pBufferInfo(info);
            vkUpdateDescriptorSets(device,write,null);
            check(vkResetCommandBuffer(cmd,0));
            check(vkBeginCommandBuffer(cmd,VkCommandBufferBeginInfo.calloc(s).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));
            vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,s.longs(set),null);
            var barrier=VkMemoryBarrier.calloc(1,s);
            barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT);
            if (timestamps!=0) {
                vkCmdResetQueryPool(cmd,timestamps,0,3);
                vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,timestamps,0);
            }
            var params=s.malloc(48);
            params.putFloat((float)v.s).putFloat((float)v.c).putFloat((float)v.t).putFloat((float)v.h)
                    .putFloat((float)v.cx).putFloat((float)v.cy).putFloat((float)v.horizontal).putFloat((float)v.step)
                    .putInt(first).putInt(target).putInt(v.side).putInt(mip).flip();
            // Bound shader work to four rays per invocation. All passes for a
            // display level share a submission and only its final image leaves VRAM.
            do {
                if (first!=0) vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,barrier,null,null);
                int next=Math.min(target,first+4);
                params.putInt(32,first).putInt(36,next);
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,params);
                vkCmdDispatch(cmd,(v.side+7)/8,(v.side+7)/8,1);
                first=next;
            } while (first<target);
            if (timestamps!=0) vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,timestamps,1);
            barrier.get(0).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT,0,barrier,null,null);
            var region=VkBufferCopy.calloc(1,s);
            region.get(0).size(v.rgba.length);
            vkCmdCopyBuffer(cmd,storage.buffer,readback.buffer,region);
            barrier.get(0).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,barrier,null,null);
            if (timestamps!=0) vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,timestamps,2);
            check(vkEndCommandBuffer(cmd));
            check(vkResetFences(device,fence));
            long before=PreviewSamples.PROFILE?System.nanoTime():0;
            check(vkQueueSubmit(queue,VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cmd.address())),fence));
            long submitted=PreviewSamples.PROFILE?System.nanoTime():0;
            check(vkWaitForFences(device,fence,true,-1L));
            long done=PreviewSamples.PROFILE?System.nanoTime():0;
            readback.mapped.get(0,v.rgba);
            v.readbacks++;
            if (PreviewSamples.PROFILE) {
                v.submitNs+=submitted-before;
                v.waitNs+=done-submitted;
                v.readNs+=System.nanoTime()-done;
                if (timestamps!=0) {
                    var times=s.mallocLong(3);
                    check(vkGetQueryPoolResults(device,timestamps,0,3,times,8,VK_QUERY_RESULT_64_BIT|VK_QUERY_RESULT_WAIT_BIT));
                    v.gpuNs+=(long)(((times.get(1)-times.get(0))&timestampMask)*period);
                    v.copyNs+=(long)(((times.get(2)-times.get(1))&timestampMask)*period);
                }
            }
        }
    }

    synchronized void release(Storage storage) {
        vkUnmapMemory(device,storage.memory);
        vkDestroyBuffer(device,storage.buffer,null);
        vkFreeMemory(device,storage.memory,null);
    }

    @Override public synchronized void close() {
        if(device!=null) {
            if (readback!=null) release(readback);
            vkDestroyQueryPool(device,timestamps,null);
            vkDestroyFence(device,fence,null);
            vkDestroyCommandPool(device,commands,null);
            vkDestroyDescriptorPool(device,pool,null);
            vkDestroyPipeline(device,pipeline,null);
            vkDestroyPipelineLayout(device,layout,null);
            vkDestroyDescriptorSetLayout(device,setLayout,null);
            vkDestroyDevice(device,null);
        }
        if(instance!=null) vkDestroyInstance(instance,null);
    }
}
