package com.android.preloadinstaller;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;

public class PlayUpdater {
    private static final String TAG = "PlayUpdater";
    private static final String BIND_UPDATE_SERVICE = "com.google.android.play.core.install.BIND_UPDATE_SERVICE";
    private static final String PACKAGE_VENDING = "com.android.vending";

    public static void main(String[] args) {
        if (args.length < 1) {
            Log.e(TAG, "Usage: app_process ... PlayUpdater <package_name>");
            return;
        }
        String targetPackage = args[0];
        Log.i(TAG, "Starting PlayUpdater for package: " + targetPackage);

        Looper.prepare();
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object thread = activityThreadClass.getMethod("systemMain").invoke(null);
            Context context = (Context) activityThreadClass.getMethod("getSystemContext").invoke(thread);
            
            Intent intent = new Intent(BIND_UPDATE_SERVICE);
            intent.setPackage(PACKAGE_VENDING);
            
            ServiceConnection conn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    Log.i(TAG, "Connected to Finsky InAppUpdateService");
                    try {
                        Parcel data = Parcel.obtain();
                        Parcel reply = Parcel.obtain();
                        data.writeInterfaceToken("com.google.android.play.core.appupdate.protocol.IAppUpdateService");
                        data.writeString(targetPackage);
                        
                        Bundle bundle = new Bundle();
                        bundle.putInt("playcore.version.code", 11004);
                        bundle.putString("package.name", targetPackage);
                        data.writeInt(1);
                        bundle.writeToParcel(data, 0);
                        
                        data.writeStrongBinder(new android.os.Binder() {
                            @Override
                            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
                                Log.i(TAG, "Callback received! code=" + code);
                                if (code == 2) { // onUpdateInfo
                                    try {
                                        data.enforceInterface("com.google.android.play.core.appupdate.protocol.IAppUpdateServiceCallback");
                                        Bundle responseBundle = null;
                                        if (data.readInt() != 0) {
                                            responseBundle = Bundle.CREATOR.createFromParcel(data);
                                        }
                                        Log.i(TAG, "Response Bundle: " + responseBundle);
                                        if (responseBundle != null) {
                                            for (String key : responseBundle.keySet()) {
                                                Log.i(TAG, "Key: " + key + ", Value: " + responseBundle.get(key));
                                            }
                                            PendingIntent pi = responseBundle.getParcelable("resolution.intent");
                                            if (pi != null) {
                                                Log.i(TAG, "Found PendingIntent! Sending it...");
                                                pi.send();
                                            }
                                        }
                                    } catch (Exception e) {
                                        Log.e(TAG, "Error in callback", e);
                                    }
                                    System.exit(0);
                                    return true;
                                }
                                return super.onTransact(code, data, reply, flags);
                            }
                        });
                        
                        service.transact(2, data, reply, 0);
                        reply.readException();
                        Log.i(TAG, "requestUpdate transaction completed. Waiting for callback...");
                        
                        data.recycle();
                        reply.recycle();
                        
                    } catch (Exception e) {
                        Log.e(TAG, "Binder transaction failed", e);
                        System.exit(1);
                    }
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    Log.w(TAG, "Disconnected from Finsky");
                    System.exit(1);
                }
            };

            boolean bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE);
            Log.i(TAG, "bindService returned: " + bound);
            if (!bound) {
                System.exit(1);
            }
            
            Looper.loop();
        } catch (Exception e) {
            Log.e(TAG, "Error in PlayUpdater", e);
            System.exit(1);
        }
    }
}
