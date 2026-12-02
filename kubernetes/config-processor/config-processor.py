import os
import re
import shutil
import threading
from concurrent.futures import ThreadPoolExecutor, as_completed

import requests
from requests.adapters import HTTPAdapter, Retry

DEFAULT_MAX_WORKERS = 16
REQUEST_TIMEOUT = 30  # seconds
thread_local = threading.local()

retry_strategy = Retry(
    total=3,
    backoff_factor=1,
    status_forcelist=[
        429,  # Too Many Requests
        500,  # Internal Server Error
        502,  # Bad Gateway
        503,  # Service Unavailable
        504,  # Gateway Timeout
    ],
    allowed_methods=["GET"],
    raise_on_status=False,
)


def copy_structure(input_dir, output_dir):
    ignore_hidden_kubernetes_dirs = shutil.ignore_patterns("..*")
    shutil.copytree(input_dir, output_dir, dirs_exist_ok=True, ignore=ignore_hidden_kubernetes_dirs)


def download_urls(urls):
    if not urls:
        return {}

    max_workers = DEFAULT_MAX_WORKERS
    while True:
        try:
            return download_urls_with_workers(urls, max_workers)
        except requests.exceptions.RequestException as error:
            if "Too many open files" not in str(error) or max_workers == 1:
                raise
            max_workers = max(max_workers // 2, 1)
            print(
                f"Too many open files while downloading URLs, retrying with {max_workers} worker(s)"
            )


def download_urls_with_workers(urls, max_workers):
    print(f"Downloading {len(urls)} unique URL(s) with {max_workers} worker(s)")

    downloaded_content = {}
    with ThreadPoolExecutor(max_workers=max_workers) as executor:
        future_to_url = {executor.submit(download_url, url): url for url in urls}
        for future in as_completed(future_to_url):
            url = future_to_url[future]
            response = future.result()
            if response.status_code == 200:
                downloaded_content[url] = response.text.strip()
            else:
                error_details = (
                    f"URL: {url}, Status Code: {response.status_code}, Reason: {response.reason}"
                )
                raise ValueError(f"Problem downloading {error_details}")
    return downloaded_content


def download_url(url):
    if not hasattr(thread_local, "session"):
        session = requests.Session()
        adapter = HTTPAdapter(max_retries=retry_strategy)
        session.mount("https://", adapter)
        session.mount("http://", adapter)
        thread_local.session = session
    return thread_local.session.get(url, timeout=REQUEST_TIMEOUT)


def replace_url_with_content(file_content, downloaded_content):
    urls = re.findall(r"\[\[URL:([^\]]*)\]\]", file_content)
    for url in set(urls):
        file_content = file_content.replace(f"[[URL:{url}]]", downloaded_content[url])
    return file_content


def make_substitutions(file_content, substitutions):
    for key, value in substitutions.items():
        file_content = file_content.replace(f"[[{key}]]", value)
    return file_content


def collect_urls(output_dir):
    urls = set()
    for root, dirs, files in os.walk(output_dir):
        for file in files:
            file_path = os.path.join(root, file)
            with open(file_path) as f:
                urls.update(re.findall(r"\[\[URL:([^\]]*)\]\]", f.read()))
    return urls


def process_files(output_dir, substitutions):
    downloaded_content = download_urls(collect_urls(output_dir))
    for root, dirs, files in os.walk(output_dir):
        for file in files:
            file_path = os.path.join(root, file)
            with open(file_path, "r+") as f:
                print(f"Processing {file_path}")
                content = f.read()
                new_content = replace_url_with_content(content, downloaded_content)
                new_content = make_substitutions(new_content, substitutions)
                if new_content != content:
                    f.seek(0)
                    f.write(new_content)
                    f.truncate()


def main(input_dir, output_dir, substitutions):
    print(f"Processing {input_dir} to {output_dir}")
    copy_structure(input_dir, output_dir)
    print(f"Copied directory structure from {input_dir} to {output_dir}")
    process_files(output_dir, substitutions)


if __name__ == "__main__":
    import sys

    input_dir = sys.argv[1]
    output_dir = sys.argv[2]

    substitutions = {}
    for var in os.environ:
        sub_start = "LOCULUSSUB_"
        if var.startswith(sub_start):
            key = var[len(sub_start) :]
            value = os.environ[var]
            substitutions[key] = value
    main(input_dir, output_dir, substitutions)
