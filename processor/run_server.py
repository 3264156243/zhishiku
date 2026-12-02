import argparse
import os
import uvicorn

parser = argparse.ArgumentParser()
parser.add_argument('--port', type=int, default=8088)
parser.add_argument('--token-file', default='../.local/processor.token')
args = parser.parse_args()
os.environ['ZHIXU_PARSER_TOKEN_FILE'] = args.token_file
uvicorn.run('server:app', host='127.0.0.1', port=args.port, access_log=False)
