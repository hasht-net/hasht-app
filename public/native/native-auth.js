(function () {
  const cap = window.Capacitor;
  if (window !== window.top || typeof cap?.nativePromise !== 'function') return;
  const nativePromise = cap.nativePromise;
  const ios = window.webkit?.messageHandlers?.hashtNativeAuth;
  const android = window.hashtNativeAuth;
  const requests = new Map();
  let nextId = 0;

  if (android) {
    android.onmessage = ({ data }) => {
      const message = JSON.parse(data);
      const resolve = requests.get(message.id);
      if (!resolve) return;
      requests.delete(message.id);
      resolve(message);
    };
  }

  cap.nativePromise = async function (plugin, method, options) {
    if (plugin !== 'NativeAuth' || (method !== 'signIn' && method !== 'takePendingAuth')) {
      return nativePromise.apply(this, arguments);
    }
    let response;
    if (ios) {
      response = await ios.postMessage({ method, options: options ?? {} });
    } else if (android) {
      const id = String(++nextId);
      const message = JSON.stringify({ id, method, options });
      response = await new Promise((resolve, reject) => {
        requests.set(id, resolve);
        try {
          android.postMessage(message);
        } catch (error) {
          requests.delete(id);
          reject(error);
        }
      });
    } else {
      throw Object.assign(new Error('Native sign-in requires an updated WebView.'), { code: 'UNAVAILABLE' });
    }
    if (response.error) throw Object.assign(new Error(response.error.message), response.error);
    return response.data;
  };
})();
