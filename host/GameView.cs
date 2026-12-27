using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading.Tasks;
using UnityEditor;
using UnityEngine;
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.LowLevel;
using UnityEngine.Rendering;
using TouchPhase = UnityEngine.InputSystem.TouchPhase;

// Loaded in memory by Unity Pipeline. No files or components are installed in the game.
public sealed class CodexGameView
{
    readonly TcpClient client = new TcpClient { NoDelay = true };
    readonly HashSet<int> active = new HashSet<int>();
    readonly Queue<byte[]> touches = new Queue<byte[]>();
    NetworkStream pipe;
    EditorWindow view;
    FieldInfo target;
    RenderTexture scaled;
    Touchscreen screen;
    int seq, width, height, fps = 60;
    volatile bool closed, sending;
    bool released, pausedHere, forwarding;
    int lastInputFrame = -1;
    Action startForwarding, stopForwarding;
    double lastContact, nextFrame;
    byte[] pixels;

    public static string Start(int port, string nonce, int edge)
    {
        if (!EditorApplication.isPlaying || !Application.isPlaying)
            return null;
        var session = new CodexGameView();
        try { return session.Connect(port, nonce, edge); }
        catch { session.Close(); throw; }
    }

    string Connect(int port, string nonce, int edge)
    {
        var type = typeof(EditorWindow).Assembly.GetType("UnityEditor.PlayModeView", true);
        const BindingFlags flags = BindingFlags.Public | BindingFlags.NonPublic;
        view = type.GetMethod("GetMainPlayModeView", flags | BindingFlags.Static).Invoke(null, null) as EditorWindow;
        target = type.GetField("m_TargetTexture", flags | BindingFlags.Instance);
        if (!view || target == null) throw new InvalidOperationException("请打开 Unity Game 窗口。");
        // Use Input System's replay scope for remote gestures even if the Editor is in the background.
        var manager = typeof(InputSystem).Assembly.GetType("UnityEngine.InputSystem.InputManager");
        Action Hook(string method) => manager?.GetMethod(method, BindingFlags.Static | BindingFlags.NonPublic)
            ?.CreateDelegate(typeof(Action)) as Action;
        startForwarding = Hook("StartEditorEventPassthrough");
        stopForwarding = Hook("StopEditorEventPassthrough");
        if (startForwarding == null || stopForwarding == null) view.Focus();
        var source = target.GetValue(view) as RenderTexture;
        if (!source) throw new InvalidOperationException("请先显示 Game 窗口。");
        width = source.width;
        height = source.height;
        if (width <= 0 || height <= 0) throw new InvalidOperationException("Game View 尚未就绪。");
        float ratio = Mathf.Min(1f, (float)edge / Mathf.Max(width, height));
        int w = Math.Max(2, Mathf.RoundToInt(width * ratio / 2) * 2);
        int h = Math.Max(2, Mathf.RoundToInt(height * ratio / 2) * 2);
        client.Connect(IPAddress.Loopback, port);
        pipe = client.GetStream();
        var hello = Encoding.ASCII.GetBytes($"{nonce} {w} {h} {width} {height}\n");
        pipe.Write(hello, 0, hello.Length);
        scaled = new RenderTexture(w, h, 0, RenderTextureFormat.ARGB32, RenderTextureReadWrite.sRGB);
        scaled.Create();
        pixels = new byte[4 + w * h * 4];
        screen = InputSystem.AddDevice<Touchscreen>("CodexPlay");
        lastContact = EditorApplication.timeSinceStartup;
        EditorApplication.update += Poll;
        AssemblyReloadEvents.beforeAssemblyReload += Close;
        EditorApplication.playModeStateChanged += Mode;
        InputSystem.onBeforeUpdate += Input;
        Capture();
        return UnityEngine.SceneManagement.SceneManager.GetActiveScene().name;
    }

    void Mode(PlayModeStateChange state)
    {
        if (state == PlayModeStateChange.ExitingPlayMode) Close();
    }

    void Poll()
    {
        if (closed || !view || !EditorApplication.isPlaying) { Close(); return; }
        try
        {
            if (client.Client.Poll(0, SelectMode.SelectRead) && client.Available == 0) { Close(); return; }
            while (client.Available >= 20)
            {
                var b = new byte[20];
                for (int n = 0; n < b.Length;)
                {
                    int read = pipe.Read(b, n, b.Length - n);
                    if (read == 0) { Close(); return; }
                    n += read;
                }
                lastContact = EditorApplication.timeSinceStartup;
                int action = BitConverter.ToInt32(b, 4);
                if (action == 0) fps = Mathf.Clamp(BitConverter.ToInt32(b, 8), 10, 60);
                else if (action == 5) { Cancel(); pausedHere = EditorApplication.isPaused = BitConverter.ToInt32(b, 8) != 0; }
                else if (action == 6) { Close(); EditorApplication.ExitPlaymode(); return; }
                else if (!EditorApplication.isPaused)
                {
                    if (touches.Count == 128) Cancel();
                    touches.Enqueue(b);
                }
            }
            double silent = EditorApplication.timeSinceStartup - lastContact;
            if (silent > 1.5 || EditorApplication.isPaused) Cancel();
            if (silent > 8) { Close(); return; }
            Forward(!Application.isFocused && (touches.Count != 0 || active.Count != 0 || Time.frameCount == lastInputFrame));
        }
        catch (IOException) { Close(); }
        catch (SocketException) { Close(); }
    }

    void Forward(bool enabled)
    {
        if (forwarding == enabled || startForwarding == null || stopForwarding == null) return;
        if (enabled) startForwarding();
        else stopForwarding();
        forwarding = enabled;
    }

    void Input()
    {
        if (InputState.currentUpdateType != InputUpdateType.Dynamic || touches.Count == 0) return;
        var changed = new HashSet<int>();
        while (touches.Count != 0)
        {
            var b = touches.Peek();
            int id = BitConverter.ToInt32(b, 8);
            int phase = BitConverter.ToInt32(b, 4);
            if (!changed.Add(id) && phase != 2) break;
            touches.Dequeue();
            if (phase == 1 ? !active.Add(id) : !active.Contains(id)) continue;
            if (phase >= 3) active.Remove(id);
            Vector2 pos = new Vector2(BitConverter.ToSingle(b, 12) * (width-1), (1f-BitConverter.ToSingle(b, 16)) * (height-1));
            Queue(id, phase == 1 ? TouchPhase.Began : phase == 2 ? TouchPhase.Moved :
                phase == 3 ? TouchPhase.Ended : TouchPhase.Canceled, pos);
            seq = BitConverter.ToInt32(b, 0);
            lastInputFrame = Time.frameCount;
        }
    }

    void Queue(int id, TouchPhase phase, Vector2 position)
    {
        InputSystem.QueueStateEvent(screen, new TouchState {
            touchId = id, phase = phase, position = position, pressure = 1f
        });
    }

    void Cancel()
    {
        touches.Clear();
        foreach (var id in active) Queue(id, TouchPhase.Canceled, new Vector2(-1000, -1000));
        active.Clear();
    }

    async void Capture()
    {
        try
        {
            while (!closed)
            {
                await Awaitable.EndOfFrameAsync();
                if (closed || sending || EditorApplication.timeSinceStartup < nextFrame) continue;
                var src = target.GetValue(view) as RenderTexture;
                if (!src || !src.IsCreated()) continue;
                if (src.width != width || src.height != height) { Close(); return; }
                nextFrame = EditorApplication.timeSinceStartup + 0.90 / fps;
                Graphics.Blit(src, scaled);
                int mark = seq;
                sending = true;
                AsyncGPUReadback.Request(scaled, 0, TextureFormat.RGBA32, request => {
                    if (request.hasError || closed) { sending = false; Close(); return; }
                    Buffer.BlockCopy(BitConverter.GetBytes(mark), 0, pixels, 0, 4);
                    Unity.Collections.NativeArray<byte>.Copy(request.GetData<byte>(), 0, pixels, 4, pixels.Length - 4);
                    Task.Run(() => {
                        try { pipe.Write(pixels, 0, pixels.Length); }
                        catch (IOException) { closed = true; }
                        catch (ObjectDisposedException) { closed = true; }
                        finally { sending = false; }
                    });
                });
            }
        }
        catch (Exception e) { Debug.LogException(e); Close(); }
    }

    void Close()
    {
        closed = true;
        if (released) return;
        released = true;
        EditorApplication.update -= Poll;
        AssemblyReloadEvents.beforeAssemblyReload -= Close;
        EditorApplication.playModeStateChanged -= Mode;
        InputSystem.onBeforeUpdate -= Input;
        Cancel();
        Forward(false);
        if (screen != null && screen.added) InputSystem.RemoveDevice(screen);
        if (pausedHere && EditorApplication.isPlaying) EditorApplication.isPaused = false;
        client.Close();
        if (scaled) UnityEngine.Object.DestroyImmediate(scaled);
    }
}
