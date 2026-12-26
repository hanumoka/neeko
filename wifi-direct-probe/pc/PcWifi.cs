// PC가 쓰던 Wi-Fi 연결을 유지한 채 폰 전용 Wi-Fi를 만든다. pcwifi.py가 컴파일하고 실행한다.
// 입력: 첫 줄 이름, 둘째 줄 암호. 입력이 닫히면 Wi-Fi를 끄고 끝낸다. 부른 프로그램이 죽어도 Wi-Fi가 남지 않는다.
// 출력: STARTED, PHONE <폰 주소>, LEFT, ERROR <이유>
using System;
using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Windows.Devices.WiFiDirect;

static class PcWifi
{
    static void Say(string line) { lock (Console.Out) { Console.WriteLine(line); Console.Out.Flush(); } }
    static void Fail(Exception error) { Say("ERROR 0x" + error.HResult.ToString("X8") + " " + error.Message.Trim()); }

    [STAThread]
    static int Main()
    {
        Console.OutputEncoding = new System.Text.UTF8Encoding(false);
        string name = Console.ReadLine(), password = Console.ReadLine();
        // FromIdAsync는 화면 스레드에서 불러야 하므로 메시지 처리 루프를 띄운다.
        SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
        var ui = SynchronizationContext.Current;
        var context = new ApplicationContext();
        var phones = new List<WiFiDirectDevice>(); // 놓치면 폰의 연결이 끊긴다.
        var publisher = new WiFiDirectAdvertisementPublisher();
        var listener = new WiFiDirectConnectionListener();
        int exitCode = 0;

        publisher.StatusChanged += (s, e) =>
        {
            if (e.Status == WiFiDirectAdvertisementPublisherStatus.Started) Say("STARTED");
            if (e.Status == WiFiDirectAdvertisementPublisherStatus.Aborted)
            {
                exitCode = 1; Say("ERROR " + e.Error);
                ui.Post(_ => context.ExitThread(), null);
            }
        };
        listener.ConnectionRequested += (s, e) =>
        {
            var request = e.GetConnectionRequest();
            ui.Post(_ =>
            {
                try
                {
                    // await는 Windows SDK가 있어야 컴파일된다. SDK가 없는 PC에서도 되도록 완료 알림을 직접 받는다.
                    WiFiDirectDevice.FromIdAsync(request.DeviceInformation.Id).Completed = (operation, status) =>
                    {
                        try
                        {
                            var phone = operation.GetResults();
                            ui.Post(__ => phones.Add(phone), null);
                            phone.ConnectionStatusChanged += (d, ___) => { if (d.ConnectionStatus == WiFiDirectConnectionStatus.Disconnected) Say("LEFT"); };
                            foreach (var pair in phone.GetConnectionEndpointPairs()) Say("PHONE " + pair.RemoteHostName);
                        }
                        catch (Exception error) { Fail(error); }
                    };
                }
                catch (Exception error) { Fail(error); }
            }, null);
        };

        publisher.Advertisement.IsAutonomousGroupOwnerEnabled = true;
        var settings = publisher.Advertisement.LegacySettings;
        settings.IsEnabled = true;
        settings.Ssid = name;
        settings.Passphrase.Password = password;

        Task.Run(() => { while (Console.ReadLine() != null) { } ui.Post(_ => context.ExitThread(), null); });
        try { publisher.Start(); Application.Run(context); }
        finally { foreach (var phone in phones) phone.Dispose(); publisher.Stop(); }
        return exitCode;
    }
}
